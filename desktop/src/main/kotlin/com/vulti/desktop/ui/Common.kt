// The pieces every screen is made of, ported from Android's Screens.kt
// (Primary, Secondary, Word, Guide, the value rows, the one-time code) and
// laid out for a desktop window as the Mac does: one column of content,
// never wider than reads well, centred in the window.
package com.vulti.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.QrCodes
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.totpCode
import com.vulti.engine.tr
import com.vulti.engine.Words

val Gutter = 16.dp

/** The widest a page's content gets: a form or a list reads badly across a whole monitor. */
private val PageWidth = 640.dp

/** Every full-size button on a page has this width, on every platform. */
private val ButtonWidth = 240.dp
private val ButtonHeight = 48.dp
private val PageButton = Modifier.width(ButtonWidth).heightIn(min = ButtonHeight)

const val DASH = "—"

/** The second and third segments of the filter pill and the labels on a row. */
val SHARED: String get() = tr("shared")
val DECOY: String get() = tr("decoy")

/** A field's label inside a sentence ("Copy password"): small letters in English only, since German keeps its capitals. */
internal fun midSentence(label: String): String = if (Words.language == "en") label.lowercase() else label

/** How a link goes (`routeName`: "local", "direct" or "relay"), as it is shown. */
internal fun routeLabel(way: String): String = when (way) {
    "local" -> tr("local"); "direct" -> tr("direct"); "relay" -> tr("relay"); else -> way
}

/** What every page button does under the finger, so no tap is blind: it
 *  shrinks a little while held, on top of the ripple. */
@Composable
internal fun rememberPress(): Pair<MutableInteractionSource, Modifier> {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(if (pressed) 60 else 180), label = "press")
    return source to Modifier.graphicsLayer { scaleX = scale; scaleY = scale }
}

/** The one prominent button of a screen. */
@Composable
fun Primary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    val (press, shrink) = rememberPress()
    Button(onClick = onClick, enabled = enabled, interactionSource = press, modifier = shrink.then(modifier.then(PageButton)),
        contentPadding = PaddingValues(horizontal = 32.dp, vertical = 10.dp)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** The button beside or under a Primary, the same size: a plain word, no outline (an outline would echo the rounded fields). */
@Composable
fun Secondary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, icon: ImageVector? = null,
              color: Color? = null) {
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, enabled = enabled, interactionSource = press, modifier = shrink.then(modifier.then(PageButton)),
        colors = if (color != null) ButtonDefaults.textButtonColors(contentColor = color) else ButtonDefaults.textButtonColors()) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/** A word in gold with no outline (the home screen's Scan and Unlock). */
@Composable
fun Word(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, enabled = enabled, interactionSource = press, modifier = shrink.then(modifier.heightIn(min = 44.dp).widthIn(min = 110.dp))) {
        if (icon != null) {
            Icon(icon, contentDescription = null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}

/** A small action in a row or a bar: Edit, Save, Remove. */
@Composable
fun Small(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color? = null) {
    val (press, shrink) = rememberPress()
    TextButton(onClick = onClick, enabled = enabled, interactionSource = press, modifier = shrink.then(modifier),
        colors = if (color != null) ButtonDefaults.textButtonColors(contentColor = color) else ButtonDefaults.textButtonColors()) {
        Text(text, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
fun Hint(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Center) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align)
}

/** The amber warning line (the vault name's). */
@Composable
fun Warning(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().background(reviewAmber.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Alert, contentDescription = null, tint = reviewAmber, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = reviewAmber)
    }
}

/** One line saying what to do now, and an optional smaller line of help. */
@Composable
fun Guide(title: String?, hint: String? = null) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!title.isNullOrEmpty()) {
            Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() })
        }
        if (!hint.isNullOrEmpty()) Hint(hint)
    }
}

/** A full window with one centred group: the status screens of setup and unlock. */
@Composable
fun CenteredPage(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
            content = content,
        )
    }
}

/** [focus] takes the keyboard focus when the screen first shows (not attached yet: ignored). */
@Composable
fun FocusOnShow(focus: FocusRequester) = LaunchedEffect(Unit) { try { focus.requestFocus() } catch (_: Exception) {} }

/** A round gold mark at the top of a screen: what the screen is about at a glance. */
@Composable
fun Badge(icon: ImageVector) {
    Box(Modifier.size(76.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, Modifier.size(34.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** A tick or cross: news, so it pops in. */
@Composable
fun StatusIcon(icon: ImageVector, tint: Color) {
    val scale = remember(icon) { Animatable(0.5f) }
    LaunchedEffect(icon) { scale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 380f)) }
    Icon(icon, contentDescription = null, tint = tint,
        modifier = Modifier.size(76.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value })
}

/**
 * A page with a bar on top: [leading] (a back arrow, Cancel, Lock), the
 * [title], [actions] on the right; then [content] in one column at most
 * [PageWidth] wide, centred.
 */
@Composable
fun BarPage(
    title: String,
    leading: @Composable RowScope.() -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    bottom: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, content = leading)
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 360.dp).semantics { heading() })
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End, content = actions)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = PageWidth).fillMaxWidth().fillMaxHeight(), content = content)
        }
        bottom()
    }
}

/** A column that scrolls, with the page's gutters: a form or a detail. */
@Composable
fun ScrollBody(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Gutter).padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
fun BackArrow(a: DesktopActions) {
    IconButton(onClick = { a.back() }) { Icon(Icons.Back, contentDescription = tr("Back")) }
}

@Composable
fun CloseButton(label: String = tr("Cancel"), onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(Icons.Close, contentDescription = label) }
}

/** A card of rows, in the raised surface colour. */
@Composable
fun VCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh), content = content)
}

@Composable
fun CardDivider() = HorizontalDivider(Modifier.padding(horizontal = Gutter), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 4.dp, top = 12.dp, bottom = 2.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** A fixed value: a small label over the value (a locked Edit's site, a file's name and size). */
@Composable
fun InfoRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Gutter, vertical = 10.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Text(value.ifEmpty { DASH }, style = MaterialTheme.typography.bodyLarge)
    }
}

/** A row with a title and something on the right (a value, a switch, a button). */
@Composable
fun SettingRow(title: String, detail: String? = null, modifier: Modifier = Modifier, titleColor: Color = Color.Unspecified,
               trailing: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = Gutter, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

@Composable
fun TrailingValue(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A labelled value with Copy; a secret is masked until revealed. */
/** A card number as printed on the card: groups of four, Amex 4-6-5. Display only; copies stay digits. */
fun spacedCardNumber(number: String): String {
    val d = number.filter(Char::isDigit)
    if (d.length == 15 && (d.startsWith("34") || d.startsWith("37"))) return "${d.substring(0, 4)} ${d.substring(4, 10)} ${d.substring(10)}"
    return d.chunked(4).joinToString(" ")
}

@Composable
fun ValueRow(label: String, value: String, secret: Boolean, a: DesktopActions, shown: String = value) {
    var reveal by remember(value) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            when {
                value.isEmpty() -> Text(DASH, style = MaterialTheme.typography.bodyLarge)
                secret && !reveal -> Text("••••••••••", style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
                secret -> SelectionContainer { Text(shown, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace) }
                else -> SelectionContainer { Text(shown, style = MaterialTheme.typography.bodyLarge) }
            }
        }
        if (secret && value.isNotEmpty()) {
            IconButton(onClick = { reveal = !reveal }) {
                Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) tr("Hide") else tr("Reveal"))
            }
        }
        IconButton(onClick = { a.copy(value, secret) }, enabled = value.isNotEmpty()) {
            Icon(Icons.Copy, contentDescription = tr("Copy {0}", midSentence(label)))
        }
    }
}

/** A live one-time code: grouped digits, a countdown ring, and Copy (cleared from the clipboard after 60 s). */
@Composable
fun TotpRow(totp: Totp, a: DesktopActions? = null, now: () -> Long = System::currentTimeMillis,
            /** The receiving device's Show code / Show CVV: the digits large. */
            large: Boolean = false) {
    // Shown on the other device, it shows here too. Read each second: a new Get starts without it, and a code runs out.
    val pieceHere = totp.piece.toInt() != 0
    var given by remember(totp) { mutableStateOf<com.vulti.engine.ShownThere?>(null) }
    if (pieceHere && a != null) LaunchedEffect(totp) {
        while (true) { given = a.shownThere(totp); kotlinx.coroutines.delay(1000) }
    }
    var code by remember(totp) { mutableStateOf("") }
    var remaining by remember(totp) { mutableStateOf(0u) }
    var period by remember(totp) { mutableStateOf(30u) }
    var failed by remember(totp) { mutableStateOf(false) }
    fun refresh() {
        try {
            val c = totpCode(totp, (now() / 1000).toULong())
            code = c.code; remaining = c.secondsRemaining; period = c.period; failed = false
        } catch (e: Throwable) {
            failed = true
        }
    }
    // The first code at once (a screenshot shows it), then every second.
    given?.let { code = it.code; remaining = (it.left ?: 0L).toUInt(); period = it.period.toUInt(); failed = false }
    if (!pieceHere && code.isEmpty() && !failed) refresh()
    if (!pieceHere) LaunchedEffect(totp) {
        while (true) {
            refresh()
            kotlinx.coroutines.delay(1000)
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = Gutter, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            // A card's CVV (`fixed`, SPEC.md 6.24) shows the same way, as "CVV".
            Text(if (totp.fixed) tr("CVV") else tr("One-time code"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            // This computer's piece only (SPEC.md 6.23): the code shows on another device of the vault.
            if (pieceHere && given == null) Text(if (LocalMainOneDevice.current) com.vulti.desktop.core.OPEN_WITH_KEY_TO_SEE
                else tr("On your other device: open Vulti there"), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else if (failed) Text(tr("Invalid code"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
            else SelectionContainer {
                Text(grouped(code), style = if (large) MaterialTheme.typography.displaySmall else MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Monospace)
            }
            if (given != null) Text(tr("from your other device"), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!failed && (!pieceHere || given != null)) {
            // A CVV does not roll over: no countdown.
            if (!totp.fixed) CountdownRing(remaining, period)
            if (a != null) {
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = { a.copy(code, true) }, enabled = code.isNotEmpty()) { Icon(Icons.Copy, contentDescription = tr("Copy code")) }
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
private fun grouped(s: String): String = if (s.length == 6 || s.length == 8) "${s.substring(0, s.length / 2)} ${s.substring(s.length / 2)}" else s

/** A field like the Mac's: large, rounded, an icon in front. [secure]: dots, with an eye to show it. */
@Composable
fun CapsuleField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    secure: Boolean = false,
    error: String? = null,
    focus: FocusRequester? = null,
    tag: String? = null,
    onSubmit: () -> Unit = {},
    trailing: (@Composable () -> Unit)? = null,
) {
    var reveal by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp)
            .let { if (focus != null) it.focusRequester(focus) else it }
            .let { if (tag != null) it.testTag(tag) else it }
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) { onSubmit(); true } else false
            },
        textStyle = MaterialTheme.typography.titleMedium,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.titleMedium) },
        leadingIcon = { Icon(icon, contentDescription = null, Modifier.size(22.dp)) },
        trailingIcon = when {
            secure -> ({
                IconButton(onClick = { reveal = !reveal }) {
                    Icon(if (reveal) Icons.VisibilityOff else Icons.Visibility, contentDescription = if (reveal) tr("Hide") else tr("Show"))
                }
            })
            else -> trailing
        },
        visualTransformation = if (secure && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            errorContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(30.dp),
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
            keyboardType = if (secure) KeyboardType.Password else KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onSubmit() }),
    )
}

/**
 * Something on top of the window: a scrim and a rounded panel, [width]
 * wide and at most the window's height. Escape or a click on the scrim
 * calls [onDismiss]. In the window, not a separate OS window, so it moves
 * with it and the screenshots show it.
 */
@Composable
fun Overlay(onDismiss: () -> Unit, width: Dp = 420.dp, content: @Composable ColumnScope.() -> Unit) {
    val focus = remember { FocusRequester() }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
            .onPreviewKeyEvent { e -> if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) { onDismiss(); true } else false }
            .focusRequester(focus).focusable(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            shadowElevation = 12.dp,
            modifier = Modifier.padding(24.dp).widthIn(max = width).fillMaxWidth()
                // Clicks inside stay inside.
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Column(content = content)
        }
    }
    FocusOnShow(focus)
}

/** A question with two answers, on top of the window (Delete, Remove, Leave). */
@Composable
fun Confirm(title: String, text: String? = null, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit,
            destructive: Boolean = true, body: (@Composable ColumnScope.() -> Unit)? = null, confirmEnabled: Boolean = true,
            dismissLabel: String = tr("Cancel")) =
    Overlay(onDismiss) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            body?.invoke(this)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(dismissLabel, onDismiss)
            Small(confirm, onConfirm, enabled = confirmEnabled, color = if (destructive) MaterialTheme.colorScheme.error else null)
        }
    }

/**
 * A Wi-Fi network's Show QR and, where this computer can, Join (APP-UI.md
 * "Cards, IDs, Wi-Fi, notes and SSH keys"), with the line saying how Join
 * went. The same on an item's detail and a locked Get.
 */
@Composable
fun WifiButtons(fields: Map<String, String>, a: DesktopActions, showQr: () -> Unit) {
    val join = LocalWifiJoin.current
    val ssid = fields["ssid"].orEmpty()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Secondary(tr("Show QR"), showQr, icon = Icons.QrScan)
            if (join != null && ssid.isNotEmpty()) {
                Secondary(tr("Join"), { a.joinWifi(ssid, fields["password"].orEmpty()) }, Modifier.testTag("joinWifi"),
                    enabled = !join.joining, icon = Icons.Wifi)
            }
        }
        join?.line?.let { Hint(it, Modifier.testTag("joinLine")) }
    }
}

