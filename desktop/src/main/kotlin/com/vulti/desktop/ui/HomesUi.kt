// Two vaults on one device (docs/APP-UI.md "Homes"): the logo as the vault's
// card, (+) beside it, the other vault's logo at the right of the page, the
// colour picker, and a vault's small logo before a row that is that vault's.
// "Home" is never said to the user: the screens say "vault".
package com.vulti.desktop.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.HomesUi
import com.vulti.engine.HomeColour
import com.vulti.engine.say
import com.vulti.engine.tr

/** What the logos and the picker do. */
class HomeActs(val switch: () -> Unit = {}, val add: (scan: Boolean) -> Unit = {}, val setColour: (String) -> Unit = {}, val picked: () -> Unit = {})

/** The two logos changing places: 1 just after the switch, 0 at rest; [front] and [other]: their centres at rest, in the window. */
class HomeSlide { val at = Animatable(0f); var front by mutableStateOf(Offset.Zero); var other by mutableStateOf(Offset.Zero) }

val LocalHomes = compositionLocalOf { HomesUi() }
val LocalHomeActs = staticCompositionLocalOf { HomeActs() }
val LocalHomeSlide = staticCompositionLocalOf { HomeSlide() }

/** Inside the app's theme: [content] in the colour of vault [home] (a sheet that comes from that vault). */
@Composable
fun OfHome(home: Int, content: @Composable () -> Unit) {
    val homes = LocalHomes.current
    if (!homes.two || home == homes.front) content() else HomeTheme(homes.colourOf(home), content)
}

/** A vault's logo, small, in its colour: before a row that is that vault's, when this device has two. */
@Composable
fun HomeLogo(colour: String, modifier: Modifier = Modifier.size(18.dp)) =
    VultiMark(modifier.semantics { contentDescription = tr("{0} vault", com.vulti.engine.HomeColour.shownName(colour)) }, fill = homeAccent(colour, isDark))

/**
 * Every request another device, member or bot makes of this one: centred, a
 * headline in the vault's colour (with two vaults, that vault's logo above
 * it), who or what under it, the choices if there are any, then the buttons,
 * a Primary with Secondary ones under it, each [RequestButton] wide. In a low
 * window [content] gives way (its list takes a weight), never the buttons.
 */
@Composable
fun RequestOverlay(onDismiss: () -> Unit, title: String, detail: String = "", notes: List<String> = emptyList(), home: Int? = null,
                   tag: String = "request", width: Dp = 440.dp, content: (@Composable ColumnScope.() -> Unit)? = null,
                   buttons: @Composable ColumnScope.() -> Unit) = Overlay(onDismiss, width) {
    Column(Modifier.fillMaxWidth().padding(start = 32.dp, end = 32.dp, top = 36.dp, bottom = 20.dp).testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val homes = LocalHomes.current
            if (homes.two && home != null) HomeLogo(homes.colourOf(home), Modifier.padding(bottom = 4.dp).size(28.dp))
            Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
            notes.forEach { Hint(it) }
        }
        if (content != null) Column(Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp), content = content)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp), content = buttons)
    }
}

/** A request's list in its card, at most [max] tall; when more is below, its bar shows. */
@Composable
fun RequestList(modifier: Modifier, max: Dp, rows: LazyListScope.() -> Unit) = VCard(modifier) {
    val at = rememberLazyListState()
    Box {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = max), at, content = rows)
        if (at.canScrollForward || at.canScrollBackward) VerticalScrollbar(rememberScrollbarAdapter(at),
            Modifier.matchParentSize().wrapContentWidth(Alignment.End).padding(horizontal = 4.dp, vertical = 8.dp),
            style = LocalScrollbarStyle.current.copy(unhoverColor = MaterialTheme.colorScheme.outline, hoverColor = MaterialTheme.colorScheme.primary))
    }
}

/** A request's buttons: as wide as the request. */
val RequestButton = Modifier.fillMaxWidth()

/** "For" and its times, as wide as the request. */
@Composable
fun RequestTimes(labels: List<String>, chosen: Int, onChoose: (Int) -> Unit, tag: String) =
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Hint(tr("For||how long"))
        Segments(labels, chosen, onChoose, tag, fill = true)
    }

/**
 * The locked home's logo: the vault in front, as its card, in its colour.
 * With one vault, a quiet (+) to its right opens Add another vault. With
 * two, a swipe from the right across it brings the other to the front
 * (as a tap on [OtherLogo] does), the two sliding past each other.
 */
@Composable
fun FrontLogo() {
    val homes = LocalHomes.current
    val acts = LocalHomeActs.current
    val slide = LocalHomeSlide.current
    var asking by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(homes.front) }
    LaunchedEffect(homes.front) {
        if (shown != homes.front) {
            shown = homes.front
            // 0.3 s; no motion with Reduce Motion.
            if (homes.two && !homes.reduceMotion) { slide.at.snapTo(1f); slide.at.animateTo(0f, tween(300)) }
        }
    }
    Box(Modifier.fillMaxWidth()
        .pointerInput(homes.two) {
            if (!homes.two) return@pointerInput
            var moved = 0f
            detectHorizontalDragGestures(onDragStart = { moved = 0f }, onDragEnd = { if (moved < -48.dp.toPx()) acts.switch() }) { _, d -> moved += d }
        }, contentAlignment = Alignment.Center) {
        Box {
            // 128dp, and the page's heading: there is no title under it. Just after a switch it comes
            // from the other logo's resting place, at that logo's size.
            VultiMark(Modifier.size(128.dp).onGloballyPositioned { slide.front = it.boundsInRoot().center }
                .graphicsLayer {
                    val t = slide.at.value
                    translationX = t * (slide.other.x - slide.front.x); translationY = t * (slide.other.y - slide.front.y)
                    scaleX = 1f - t / 2f; scaleY = 1f - t / 2f
                }
                .semantics { contentDescription = "Vulti"; heading() }.testTag("frontLogo"))
            // Quiet grey, on the logo's centre line, 30dp from its edge.
            if (homes.canAdd && !homes.two) Box(Modifier.align(Alignment.CenterEnd).offset(x = 68.dp).size(48.dp).clip(CircleShape)
                .clickable(role = Role.Button) { asking = true }.semantics { contentDescription = tr("Add another vault") }.testTag("addAnotherVault"),
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(28.dp).border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape), contentAlignment = Alignment.Center) {
                    Text("+", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (asking) AddAnotherVaultDialog(onAdd = { asking = false; acts.add(false) }, onScan = { asking = false; acts.add(true) }, onDismiss = { asking = false })
}

/**
 * The other vault's logo: whole, half the front logo's size (64dp), in its
 * own colour, with its Inbox number at its top left when something waits
 * there. All of it takes the tap, which brings that vault to the front.
 * It takes the caller's whole width and puts itself with its centre at
 * 75% of it; the caller sets it level with the front logo's centre. Just after a switch it comes from the
 * centre, at the front logo's size.
 */
@Composable
fun OtherLogo(modifier: Modifier = Modifier) {
    val homes = LocalHomes.current
    val other = homes.other ?: return
    val acts = LocalHomeActs.current
    val slide = LocalHomeSlide.current
    val n = homes.otherInbox
    // Its centre at 75% of the width; on a narrow window far enough right that the two never touch.
    Box(modifier.layout { measurable, constraints ->
            val p = measurable.measure(constraints.copy(minWidth = 0))
            val w = constraints.maxWidth
            layout(w, p.height) {
                val cx = maxOf(0.75f * w, w / 2f + ((128 + 64) * 0.34f + 8f).dp.toPx())
                p.place((cx - p.width / 2f).roundToInt(), 0)
            }
        }.size(64.dp).onGloballyPositioned { slide.other = it.boundsInRoot().center }
        .graphicsLayer {
            val t = slide.at.value
            translationX = t * (slide.front.x - slide.other.x); translationY = t * (slide.front.y - slide.other.y)
            scaleX = 1f + t; scaleY = 1f + t
        }
        .clickable(role = Role.Button) { acts.switch() }
        .semantics { contentDescription = if (n > 0) tr("Your other vault, {0} in its Inbox", n) else tr("Your other vault") }.testTag("otherLogo")) {
        VultiMark(Modifier.fillMaxSize(), fill = homeAccent(other, isDark))
        if (n > 0) Badge(Modifier.align(Alignment.TopStart).testTag("otherInbox")) { Text(if (n > 99) "99+" else "$n") }
    }
}

/** The eight colours as round swatches; [inUse] (the other vault's) is greyed with "In use". */
@Composable
fun ColourSwatches(chosen: String, inUse: String?, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HomeColour.ALL.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                row.forEach { c ->
                    val taken = c == inUse
                    val name = HomeColour.shownName(c)
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Box(Modifier.size(44.dp).clip(CircleShape)
                            .then(if (c == chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                            .clickable(enabled = !taken, role = Role.RadioButton) { onPick(c) }
                            .semantics { contentDescription = if (taken) tr("{0}, in use", name) else if (c == chosen) tr("{0}, chosen", name) else name }
                            .testTag("colour-$c"), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(32.dp).alpha(if (taken) 0.3f else 1f).background(homeAccent(c, isDark), CircleShape))
                        }
                        // Kept as a line of its own height under every swatch, so the rows stay level.
                        Text(if (taken) tr("In use") else "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** After a second vault is added: its colour, the logo drawn in the chosen one above the swatches. */
@Composable
fun ColourPicker() {
    val homes = LocalHomes.current
    val acts = LocalHomeActs.current
    if (!homes.picking) return
    Overlay(acts.picked, width = 380.dp) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(tr("Pick a colour for this vault"), style = MaterialTheme.typography.titleLarge)
            PickerBody()
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(tr("Done"), acts.picked, Modifier.testTag("colourDone"))
        }
    }
}

@Composable
private fun PickerBody() {
    val homes = LocalHomes.current
    val acts = LocalHomeActs.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        VultiMark(Modifier.size(64.dp))
        ColourSwatches(homes.colour, homes.inUse ?: homes.other) { acts.setColour(it) }
    }
}

/**
 * Storage unread (the move into homes left a vault's files at the root):
 * in place of the locked home, which could offer nothing safely.
 */
@Composable
fun StorageUnread(retry: () -> Unit, aside: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically)) {
        VultiMark(Modifier.size(64.dp))
        Text(say(com.vulti.engine.STORAGE_PROBLEM), style = MaterialTheme.typography.bodyLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        androidx.compose.material3.Button(onClick = retry, modifier = Modifier.testTag("storageRetry")) { Text(tr("Try again")) }
        if (aside != null) {
            // The move ran and left files whose names the vault's folder already has: nothing more will move.
            Text(tr("Some files from an earlier version are still beside the vault and could not be read in. You can set them aside: they stay on this device and nothing is deleted."),
                style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            androidx.compose.material3.TextButton(onClick = aside, modifier = Modifier.testTag("storageSetAside")) { Text(tr("Set aside and continue")) }
        }
    }
}

/**
 * On the locked home of a vault that Add device saved and that was never
 * opened on this computer: "Remove this vault", asked once more before it
 * goes. Shown for no other vault.
 */
@Composable
fun RemoveUnopened(onRemove: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    Small(com.vulti.engine.REMOVE_UNOPENED, { asking = true }, Modifier.testTag("removeUnopened"))
    if (asking) Overlay({ asking = false }, width = 400.dp) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp)) {
            Text(com.vulti.engine.REMOVE_UNOPENED_ASK, style = MaterialTheme.typography.bodyMedium)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(tr("Cancel"), { asking = false })
            Small(tr("Remove"), { asking = false; onRemove() }, Modifier.testTag("removeUnopenedConfirm"))
        }
    }
}

/** (+): a second vault on this device. The same two a device with no vault has. */
@Composable
fun AddAnotherVaultDialog(onAdd: () -> Unit, onScan: () -> Unit, onDismiss: () -> Unit) {
    Overlay(onDismiss, width = 400.dp) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(tr("Add another vault"), style = MaterialTheme.typography.titleLarge)
            Text(ADD_ANOTHER_VAULT, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
            Small(tr("Cancel"), onDismiss)
            Small(tr("Scan"), onScan, Modifier.testTag("addAnotherScan"))
            Small(tr("Add vault"), onAdd, Modifier.testTag("addAnotherAdd"))
        }
    }
}

val ADD_ANOTHER_VAULT: String get() = tr("Keep a second vault on this device, apart from this one. Each has its own code, decoy and inbox.")
