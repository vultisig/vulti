// Help sheets: the (?) on a screen opens two or three simple pictures, one
// line each, then Got it. The same sheets, words and pictures as the Apple
// apps (apple/Shared/UI/HelpViews.swift), drawn here in the app's gold.
// Gold carries the meaning; grey is off, lost or not involved. A dotted
// line is linked, a solid line is working together now.
@file:OptIn(ExperimentalMaterial3Api::class)

package com.vulti.app.ui

import kotlinx.coroutines.launch
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.engine.say
import com.vulti.engine.shown
import com.vulti.engine.tr

enum class HelpTopic(private val en: String) {
    HowItWorks(shown("How Vulti works")),
    Unlocking(shown("Unlocking")),
    WhileLocked(shown("While locked")),
    Autofill(shown("Filling in browsers")),
    NewDevice(shown("Replacing a device")),
    Vault(shown("Your vault")),
    Decoy(shown("The decoy vault")),
    Sharing(shown("Sharing"));

    val title: String get() = say(en)

    val panels: List<HelpPanel>
        get() = when (this) {
            HowItWorks -> listOf(
                HelpPanel(tr("Your vault lives on 3 devices, or on 2 and an emergency key. Each holds one key piece."), Sketch::threeDevices),
                HelpPanel(tr("Any 2 pieces together unlock it. One alone can't, so a lost device is safe."), Sketch::twoOfThree),
                HelpPanel(tr("To unlock, scan your other device's code, then your fingerprint."), Sketch::quickUnlock),
            )
            Vault -> listOf(
                HelpPanel(tr("Changes sync with your other device while both are open."), Sketch::linkedOpen),
                HelpPanel(tr("Logins added while locked join the vault here."), Sketch::addLocked),
            )
            Unlocking -> listOf(
                HelpPanel(tr("Unlock, type your vault name, then your fingerprint. A code appears."), Sketch::unlockSteps),
                HelpPanel(tr("Scan it with another device. Changes sync while both are open."), Sketch::linkedOpen),
            )
            WhileLocked -> listOf(
                HelpPanel(tr("Get finds a login without unlocking, with just your fingerprint."), Sketch::getLocked),
                HelpPanel(tr("Add saves now. It joins the vault at the next unlock."), Sketch::addLocked),
            )
            Autofill -> listOf(
                HelpPanel(tr("Choose Vulti as your autofill service in Settings. In Chrome, also allow another service."),
                    Sketch::autofillService),
                HelpPanel(tr("In a login field, pick Vulti. One match fills; similar sites ask first."), Sketch::fillField),
            )
            NewDevice -> listOf(
                HelpPanel(tr("Lost or replacing a device?"), Sketch::lostDevice),
                HelpPanel(tr("Your other two devices, or one and your emergency key, bring in the new one."), Sketch::bringIn),
                HelpPanel(tr("The old one's key piece stops working, even if it is found."), Sketch::oldRevoked),
            )
            Decoy -> listOf(
                HelpPanel(tr("Choose what the decoy shows with Add to decoy."), Sketch::decoyRows),
                HelpPanel(tr("Any other vault name opens the decoy. It looks like a real vault."), Sketch::decoyOpens),
                HelpPanel(DECOY_GET_LINE, Sketch::decoyGet),
            )
            Sharing -> listOf(
                HelpPanel(tr("Choose what to share with Share, or by kind in Settings, under Sharing."), Sketch::sharedRows),
                HelpPanel(tr("To add someone, tap Show share code. They scan it with their device."), Sketch::shareCode),
                HelpPanel(tr("They can look up, update and add to what you share. They can't unlock or see anything else."), Sketch::shareLimits),
            )
        }
}

class HelpPanel(val caption: String, val draw: (Sketch) -> Unit)

/** Got it on a help sheet hides that topic's (?) for good; a swipe down or Back only closes the sheet. */
object HelpDone {
    private val done = androidx.compose.runtime.mutableStateMapOf<HelpTopic, Boolean>()
    private fun prefs(c: Context) = c.getSharedPreferences("help", Context.MODE_PRIVATE)
    fun isDone(c: Context, t: HelpTopic): Boolean = done[t] ?: prefs(c).getBoolean("done.${t.name}", false)
    fun set(c: Context, t: HelpTopic) {
        prefs(c).edit().putBoolean("done.${t.name}", true).apply()
        done[t] = true
    }
}

/** The (?) that opens a help sheet. Gone once its sheet's Got it is pressed. */
@Composable
fun HelpButton(topic: HelpTopic, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var showing by rememberSaveable(topic) { mutableStateOf(false) }
    if (HelpDone.isDone(context, topic) && !showing) return
    IconButton(onClick = { showing = true }, modifier = modifier) {
        Icon(Icons.Help, contentDescription = tr("Help: {0}", topic.title), tint = MaterialTheme.colorScheme.primary)
    }
    if (showing) HelpSheet(topic) { showing = false }
}

/** Shows [topic] once per device by itself, then never again. */
@Composable
fun HelpOnce(topic: HelpTopic) {
    val context = LocalContext.current
    var showing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(topic) {
        val prefs = context.getSharedPreferences("help", Context.MODE_PRIVATE)
        val key = "seen.${topic.name}"
        if (!prefs.getBoolean(key, false)) {
            prefs.edit().putBoolean(key, true).apply()
            showing = true
        }
    }
    if (showing) HelpSheet(topic) { showing = false }
}

@Composable
fun HelpSheet(topic: HelpTopic, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Got it: the sheet slides away first, and only then is the (?) gone; hiding
    // the (?) at once took the sheet out mid-animation and could leave it up.
    val gotIt: () -> Unit = {
        scope.launch { sheet.hide() }.invokeOnCompletion { HelpDone.set(context, topic); onDismiss() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(topic.title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            topic.panels.forEach { p ->
                Column(Modifier.widthIn(max = 440.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HelpPicture(p.draw)
                    Text(p.caption, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurface)
                }
            }
            Button(onClick = gotIt, modifier = Modifier.padding(top = 4.dp).heightIn(min = 56.dp).widthIn(min = 240.dp)) {
                Text(tr("Got it"), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** One picture: drawn on a 320 x 150 grid, scaled to the sheet's width. */
@Composable
private fun HelpPicture(draw: (Sketch) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ink = Ink(c.primary, c.primaryContainer, c.outlineVariant, c.onSurface, c.onSurfaceVariant, c.surface, c.error, decoyRed, linkedGreen)
    val measurer = rememberTextMeasurer()
    val icons = SketchIcons(rememberVectorPainter(Icons.Lock), rememberVectorPainter(Icons.Search), rememberVectorPainter(Icons.Key))
    Canvas(
        Modifier.fillMaxWidth().aspectRatio(Sketch.W / Sketch.H)
            .background(c.surfaceContainer, RoundedCornerShape(18.dp))
            .clearAndSetSemantics { },
    ) {
        val k = size.width / Sketch.W
        withTransform({ scale(k, k, pivot = Offset.Zero) }) { draw(Sketch(this, measurer, ink, icons)) }
    }
}

class Ink(val gold: Color, val soft: Color, val dim: Color, val ink: Color, val muted: Color, val paper: Color,
          val error: Color, val decoy: Color, val shared: Color)

class SketchIcons(val lock: VectorPainter, val search: VectorPainter, val key: VectorPainter)

/**
 * The parts every picture reuses: Mac, phone, key piece, Vulti's shield,
 * fields, links. Coordinates are on the 320 x 150 grid.
 */
class Sketch(val d: DrawScope, private val measurer: TextMeasurer, val c: Ink, private val icons: SketchIcons) {
    companion object {
        const val W = 320f
        const val H = 150f
    }

    private fun stroke(w: Float = 2.5f, dash: Boolean = false) = Stroke(
        width = w, cap = StrokeCap.Round, join = StrokeJoin.Round,
        pathEffect = if (dash) PathEffect.dashPathEffect(floatArrayOf(2f, 6f)) else null,
    )

    fun line(p: Path, color: Color = c.gold, w: Float = 2.5f, dash: Boolean = false) =
        d.drawPath(p, color, style = stroke(w, dash))

    fun fill(p: Path, color: Color) = d.drawPath(p, color, style = Fill)

    fun rect(r: Rect, radius: Float, fill: Color? = null, stroke: Color? = null, w: Float = 2.5f) {
        val p = Path().apply { addRoundRect(RoundRect(r, CornerRadius(radius))) }
        fill?.let { fill(p, it) }
        stroke?.let { line(p, it, w) }
    }

    fun disc(x: Float, y: Float, r: Float, color: Color) = d.drawCircle(color, r, Offset(x, y))

    private fun seg(vararg pts: Float): Path = Path().apply {
        moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size) { lineTo(pts[i], pts[i + 1]); i += 2 }
    }

    /** Text centred on (x, y), or starting at x when [leading]. Sizes are grid units. */
    private fun style(size: Float, bold: Boolean, color: Color = Color.Unspecified) = TextStyle(color = color,
        fontSize = with(d) { size.toSp() }, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal)

    private fun width(s: String, size: Float, bold: Boolean = false): Float =
        measurer.measure(s, style(size, bold)).size.width.toFloat().coerceAtLeast(1f)

    fun text(s: String, x: Float, y: Float, size: Float = 11f, color: Color = c.muted,
             bold: Boolean = false, leading: Boolean = false, max: Float = Float.MAX_VALUE) {
        // Smaller where a language's word is wider than its place ([max]).
        val fits = minOf(1f, max / width(s, size, bold))
        val layout = measurer.measure(s, style(size * fits, bold, color))
        val w = layout.size.width.toFloat()
        val h = layout.size.height.toFloat()
        d.drawText(layout, topLeft = Offset(if (leading) x else x - w / 2, y - h / 2))
    }

    private fun icon(p: VectorPainter, r: Rect, color: Color = c.gold) {
        d.translate(r.left, r.top) { with(p) { draw(Size(r.width, r.height), colorFilter = ColorFilter.tint(color)) } }
    }

    /** Dotted: linked. Solid: working together now. */
    fun link(x1: Float, y1: Float, x2: Float, y2: Float, solid: Boolean = false) =
        if (solid) line(seg(x1, y1, x2, y2), w = 3f) else line(seg(x1, y1, x2, y2), w = 2f, dash = true)

    /** A dotted step arrow between two steps of a flow. */
    fun step(x1: Float, y1: Float, x2: Float, y2: Float) {
        link(x1, y1, x2, y2)
        line(seg(x2 - 5, y2 - 5, x2, y2, x2 - 5, y2 + 5), w = 2f)
    }

    /** A Mac in the box (drawn as 110 x 80). Returns its screen. */
    fun mac(x: Float, y: Float, w: Float, on: Boolean = true): Rect {
        val k = w / 110f
        val col = if (on) c.gold else c.dim
        val screen = Rect(x + 7 * k, y + 3 * k, x + 103 * k, y + 65 * k)
        rect(screen, 7 * k, fill = c.paper, stroke = col)
        line(Path().apply {
            moveTo(x + 2 * k, y + 72 * k); lineTo(x + 108 * k, y + 72 * k)
            lineTo(x + 102 * k, y + 78 * k); lineTo(x + 8 * k, y + 78 * k); close()
        }, col)
        return screen
    }

    /** A phone in the box (drawn as 48 x 84). Returns its screen. */
    fun phone(x: Float, y: Float, w: Float, on: Boolean = true, fill: Color? = null): Rect {
        val k = w / 48f
        val col = if (on) c.gold else c.dim
        val body = Rect(x + 2 * k, y + 2 * k, x + 46 * k, y + 82 * k)
        rect(body, 10 * k, fill = fill ?: c.paper, stroke = col)
        line(seg(x + 18 * k, y + 9 * k, x + 30 * k, y + 9 * k), col)
        return Rect(body.left + 6 * k, body.top + 14 * k, body.right - 6 * k, body.bottom - 14 * k)
    }

    /** A key piece, 30 x 16, its left edge at [x], centred on [y]. */
    fun key(x: Float, y: Float, on: Boolean = true, broken: Boolean = false) {
        val col = if (on) c.gold else c.dim
        if (on) disc(x + 8, y, 6f, c.soft)
        d.drawCircle(col, 6f, Offset(x + 8, y), style = stroke())
        line(seg(x + 14, y, x + 27, y), col)
        line(seg(x + 23, y, x + 23, y + 5), col)
        line(seg(x + 27, y, x + 27, y + 4), col)
        if (broken) line(seg(x + 16, y - 8, x + 22, y + 9), c.error)
    }

    /** Vulti's mark: the shield with a keyhole, in the square at (x, y). */
    fun shield(x: Float, y: Float, size: Float) {
        val k = size / 100f
        fun px(v: Float) = x + v * k
        fun py(v: Float) = y + v * k
        fill(Path().apply {
            moveTo(px(50f), py(10f)); lineTo(px(84f), py(22f)); lineTo(px(84f), py(46f))
            cubicTo(px(84f), py(68f), px(70f), py(84f), px(50f), py(92f))
            cubicTo(px(30f), py(84f), px(16f), py(68f), px(16f), py(46f))
            lineTo(px(16f), py(22f)); close()
        }, c.gold)
        disc(px(50f), py(48f), 8 * k, c.paper)
        fill(Path().apply {
            moveTo(px(46f), py(52f)); lineTo(px(54f), py(52f)); lineTo(px(56.5f), py(68f)); lineTo(px(43.5f), py(68f)); close()
        }, c.paper)
    }

    /** A small QR code, [size] square, at (x, y). */
    fun qr(x: Float, y: Float, size: Float) {
        val k = size / 46f
        fun box(bx: Float, by: Float, w: Float, h: Float, col: Color) =
            d.drawRect(col, Offset(x + bx * k, y + by * k), Size(w * k, h * k))
        for ((bx, by) in listOf(0f to 0f, 32f to 0f, 0f to 32f)) {
            rect(Rect(x + bx * k, y + by * k, x + (bx + 14) * k, y + (by + 14) * k), 2 * k, fill = c.gold)
            box(bx + 4, by + 4, 6f, 6f, c.paper)
        }
        for (b in listOf(floatArrayOf(19f, 2f, 6f, 6f), floatArrayOf(19f, 13f, 9f, 6f), floatArrayOf(32f, 20f, 6f, 9f),
            floatArrayOf(20f, 25f, 6f, 6f), floatArrayOf(40f, 34f, 6f, 12f), floatArrayOf(20f, 38f, 12f, 6f))) {
            box(b[0], b[1], b[2], b[3], c.gold)
        }
    }

    /** A rounded text field. */
    fun field(r: Rect, value: String, iconKind: String? = null, placeholder: Boolean = false) {
        rect(r, r.height / 2, fill = c.paper, stroke = c.gold, w = 2f)
        var x = r.left + 12
        when (iconKind) {
            "key" -> { icon(icons.key, Rect(x - 1, r.center.y - 7, x + 13, r.center.y + 7), c.muted); x += 17 }
            "search" -> { icon(icons.search, Rect(x - 1, r.center.y - 7, x + 13, r.center.y + 7), c.muted); x += 17 }
        }
        text(value, x, r.center.y, color = if (placeholder) c.muted else c.ink, leading = true)
    }

    /** The owner check: a fingerprint on a soft disc. */
    fun bio(x: Float, y: Float, r: Float = 24f) {
        disc(x, y, r, c.soft)
        val s = r / 24f
        for ((i, rr) in listOf(4f, 8f, 12f).withIndex()) {
            val rad = rr * s
            val start = if (i == 0) 200f else 190f
            d.drawArc(c.gold, start, if (i == 0) 230f else 250f - i * 20f, false,
                Offset(x - rad, y - rad + 2 * s), Size(2 * rad, 2 * rad), style = stroke(1.8f * s))
        }
        line(seg(x, y + 2 * s, x, y + 9 * s), w = 1.8f * s)
    }

    /** List rows on a screen; [tags] marks rows shown in the decoy. */
    fun rows(r: Rect, count: Int, tags: Set<Int> = emptySet(), tag: String = tr("decoy"), tagColor: Color = c.decoy) {
        val h = r.height / count
        for (i in 0 until count) {
            val y = r.top + i * h + h / 2
            rect(Rect(r.left, y - 5, r.left + r.width * 0.42f, y - 1), 2f, fill = c.ink.copy(alpha = 0.7f))
            rect(Rect(r.left, y + 2, r.left + r.width * 0.6f, y + 5), 1.5f, fill = c.dim)
            if (i in tags) {
                val w = maxOf(30f, width(tag, 7.5f, bold = true) + 9f)
                val t = Rect(r.right - w, y - 6, r.right, y + 6)
                rect(t, 6f, fill = tagColor.copy(alpha = 0.18f))
                text(tag, t.center.x, t.center.y, size = 7.5f, color = tagColor, bold = true)
            }
            if (i < count - 1) line(seg(r.left, r.top + (i + 1) * h, r.right, r.top + (i + 1) * h), c.dim, w = 0.75f)
        }
    }

    /** A radio button, selected or not. */
    fun radio(x: Float, y: Float, on: Boolean) {
        d.drawCircle(if (on) c.gold else c.dim, 9f, Offset(x, y), style = stroke(2f))
        if (on) disc(x, y, 5f, c.gold)
    }

    fun lock(r: Rect, color: Color = c.gold) = icon(icons.lock, r, color)

    /** An open padlock on a gold disc. */
    fun openLock(x: Float, y: Float, r: Float) {
        disc(x, y, r, c.gold)
        val s = r / 12f
        rect(Rect(x - 6 * s, y - 1 * s, x + 6 * s, y + 7 * s), 2 * s, fill = c.paper)
        line(Path().apply {
            moveTo(x - 3.5f * s, y - 1 * s); lineTo(x - 3.5f * s, y - 4 * s)
            cubicTo(x - 3.5f * s, y - 9 * s, x + 3.5f * s, y - 9 * s, x + 4 * s, y - 5 * s)
        }, c.paper, w = 2f * s)
    }

    fun labels(vararg items: Pair<String, Float>, y: Float = 132f) {
        // One size for the row: small enough that no two touch and none leaves the 320 wide picture.
        val half = items.map { width(it.first, 10.5f) / 2 }
        var fits = 1f
        for ((i, item) in items.withIndex()) {
            fits = minOf(fits, minOf(item.second, 320f - item.second) / half[i])
            if (i > 0) fits = minOf(fits, (item.second - items[i - 1].second - 6f) / (half[i] + half[i - 1]))
        }
        for ((s, x) in items) text(s, x, y, size = 10.5f * fits)
    }

    // ---- the pictures ----

    fun threeDevices() {
        link(84f, 96f, 120f, 80f); link(236f, 96f, 200f, 80f)
        mac(105f, 14f, 110f)
        phone(34f, 56f, 48f); phone(238f, 56f, 48f)
        key(145f, 46f); key(43f, 102f); key(247f, 102f)
    }

    fun twoOfThree() {
        link(84f, 88f, 112f, 66f, solid = true)
        mac(105f, 14f, 110f)
        phone(34f, 56f, 48f); phone(238f, 56f, 48f, on = false)
        key(145f, 46f); key(43f, 102f); key(247f, 102f, on = false)
        openLock(104f, 116f, 15f)
        lock(Rect(290f, 117f, 310f, 137f), c.dim)
    }

    /** The quick unlock: the Mac shows its code, a phone scans it, fingerprint, open. */
    fun quickUnlock() {
        val screen = mac(10f, 26f, 118f)
        qr(screen.center.x - 21, screen.center.y - 21, 42f)
        step(132f, 66f, 154f, 66f)
        val ps = phone(160f, 22f, 50f)
        val a = Rect(ps.left + 2, ps.top + 8, ps.right - 2, ps.bottom - 8)
        for ((px, py, dx, dy) in listOf(
            floatArrayOf(a.left, a.top, 1f, 1f), floatArrayOf(a.right, a.top, -1f, 1f),
            floatArrayOf(a.right, a.bottom, -1f, -1f), floatArrayOf(a.left, a.bottom, 1f, -1f))) {
            line(seg(px, py + 7 * dy, px, py, px + 7 * dx, py), w = 2f)
        }
        line(seg(a.left + 3, a.center.y, a.right - 3, a.center.y))
        step(216f, 66f, 236f, 66f)
        bio(264f, 66f, 22f)
        openLock(296f, 98f, 12f)
        labels(tr("One shows") to 69f, tr("Other scans") to 185f, tr("Fingerprint") to 264f, y = 134f)
    }

    fun unlockSteps() {
        field(Rect(12f, 56f, 120f, 86f), "••••••••", "key")
        step(126f, 71f, 148f, 71f)
        bio(178f, 71f)
        step(208f, 71f, 230f, 71f)
        rect(Rect(238f, 36f, 308f, 106f), 10f, fill = c.paper)
        qr(250f, 48f, 46f)
        labels(tr("Vault name") to 66f, tr("Fingerprint") to 178f, tr("Code") to 273f, y = 128f)
    }

    fun linkedOpen() {
        link(156f, 70f, 204f, 70f, solid = true)
        val m = mac(30f, 20f, 124f)
        rows(Rect(m.left + 12, m.top + 10, m.right - 12, m.bottom - 10), 3)
        val p = phone(214f, 20f, 52f)
        rows(Rect(p.left + 1, p.top + 4, p.right - 1, p.bottom - 4), 3)
        val wide = maxOf(64f, width(tr("Linked"), 10f) + 29f)
        val pill = Rect(160f - wide / 2, 124f, 160f + wide / 2, 142f)
        rect(pill, 9f, fill = c.paper)
        disc(pill.left + 11, pill.center.y, 3.5f, Color(0xFF34C759))
        text(tr("Linked"), pill.left + 19, pill.center.y, size = 10f, color = c.ink, leading = true)
    }

    fun getLocked() {
        field(Rect(12f, 56f, 116f, 86f), "northbank", "search")
        step(122f, 71f, 144f, 71f)
        bio(174f, 71f)
        step(202f, 71f, 220f, 71f)
        val card = Rect(226f, 38f, 314f, 104f)
        rect(card, 10f, fill = c.paper, stroke = c.gold, w = 2f)
        text("northbank.com.au", card.left + 8, card.top + 14, size = 8f, color = c.gold, bold = true, leading = true)
        text("aj@mail", card.left + 8, card.top + 32, size = 9.5f, color = c.ink, leading = true)
        for (i in 0 until 6) disc(card.left + 11 + i * 8, card.top + 50, 2.5f, c.gold)
        labels(tr("Get") to 64f, tr("Fingerprint") to 174f, tr("Found") to 270f, y = 128f)
    }

    fun addLocked() {
        disc(56f, 70f, 24f, c.gold)
        line(seg(46f, 70f, 66f, 70f), c.paper, 3f); line(seg(56f, 60f, 56f, 80f), c.paper, 3f)
        step(90f, 70f, 126f, 70f)
        disc(160f, 70f, 24f, c.soft)
        d.drawCircle(c.gold, 12f, Offset(160f, 70f), style = stroke(2.2f))
        line(seg(160f, 62f, 160f, 70f, 166f, 74f), w = 2.2f)
        step(194f, 70f, 230f, 70f)
        shield(236f, 38f, 64f)
        labels(tr("Add") to 56f, tr("Waits, safe") to 160f, tr("Next unlock") to 268f, y = 124f)
    }

    fun autofillService() {
        rect(Rect(30f, 18f, 290f, 132f), 14f, fill = c.paper)
        text(tr("AUTOFILL SERVICE"), 48f, 38f, size = 10f, bold = true, leading = true)
        radio(58f, 65f, false)
        rect(Rect(78f, 61f, 150f, 69f), 4f, fill = c.dim.copy(alpha = 0.7f))
        line(seg(48f, 88f, 270f, 88f), c.dim, 1f)
        radio(58f, 110f, true)
        shield(74f, 96f, 28f)
        text("Vulti", 106f, 110f, size = 14f, color = c.ink, bold = true, leading = true)
    }

    fun fillField() {
        rect(Rect(14f, 38f, 118f, 64f), 7f, fill = c.paper, stroke = c.gold, w = 2f)
        text(tr("Username"), 24f, 51f, leading = true)
        rect(Rect(14f, 70f, 118f, 104f), 9f, fill = c.paper, stroke = c.gold, w = 1.5f)
        shield(20f, 74f, 26f)
        text("Vulti", 50f, 87f, size = 12f, color = c.ink, bold = true, leading = true)
        step(126f, 76f, 148f, 76f)
        bio(178f, 76f, 26f)
        step(210f, 76f, 228f, 76f)
        rect(Rect(234f, 50f, 310f, 72f), 6f, fill = c.paper, stroke = c.gold, w = 2f)
        text("aj@mail", 242f, 61f, size = 10f, color = c.ink, leading = true)
        rect(Rect(234f, 80f, 310f, 102f), 6f, fill = c.paper, stroke = c.gold, w = 2f)
        for (i in 0 until 5) disc(246f + i * 10, 91f, 3f, c.gold)
        labels(tr("Tap the field") to 66f, tr("Fingerprint") to 178f, tr("Filled") to 272f, y = 130f)
    }

    fun lostDevice() {
        mac(44f, 30f, 100f)
        phone(160f, 40f, 44f)
        phone(236f, 40f, 44f, on = false)
        disc(258f, 78f, 13f, c.error.copy(alpha = 0.15f))
        line(seg(252f, 72f, 264f, 84f), c.error, 2f); line(seg(264f, 72f, 252f, 84f), c.error, 2f)
        text("?", 290f, 38f, size = 22f, bold = true)
    }

    fun bringIn() {
        link(134f, 74f, 150f, 74f, solid = true)
        mac(18f, 32f, 112f)
        phone(154f, 32f, 46f)
        key(58f, 62f); key(162f, 76f)
        step(208f, 74f, 236f, 74f)
        phone(244f, 32f, 46f, fill = c.soft)
        key(252f, 76f)
        text(tr("new"), 267f, 126f, size = 10.5f, color = c.gold, bold = true)
    }

    fun oldRevoked() {
        phone(60f, 30f, 50f, on = false)
        key(70f, 76f, on = false, broken = true)
        step(126f, 74f, 176f, 74f)
        lock(Rect(190f, 52f, 234f, 96f))
        labels(tr("Old device") to 85f, tr("Locked out") to 212f, y = 134f)
    }

    fun decoyRows() {
        val card = Rect(50f, 18f, 270f, 132f)
        rect(card, 14f, fill = c.paper)
        rows(Rect(card.left + 16, card.top + 10, card.right - 16, card.bottom - 10), 4, setOf(1, 3))
    }

    fun decoyOpens() {
        field(Rect(12f, 56f, 132f, 86f), tr("Other name"), "key", placeholder = true)
        step(140f, 71f, 164f, 71f)
        val p = phone(176f, 20f, 56f)
        rows(Rect(p.left + 1, p.top + 4, p.right - 1, p.bottom - 4), 3)
        text(tr("looks real"), 272f, 71f, size = 10.5f, max = 88f)
    }

    fun decoyGet() {
        val button = Rect(24f, 52f, 96f, 90f)
        rect(button, 19f, fill = c.gold)
        text(tr("Get"), button.center.x, button.center.y, size = 13f, color = c.paper, bold = true, max = button.width - 14)
        text(tr("hold"), 116f, 71f, size = 11f, color = c.gold, bold = true)
        step(134f, 71f, 158f, 71f)
        val card = Rect(168f, 28f, 304f, 114f)
        rect(card, 12f, fill = c.paper)
        rows(Rect(card.left + 12, card.top + 10, card.right - 12, card.bottom - 10), 2, setOf(0, 1))
    }

    // 8. Sharing

    fun sharedRows() {
        val card = Rect(50f, 18f, 270f, 132f)
        rect(card, 14f, fill = c.paper)
        rows(Rect(card.left + 16, card.top + 10, card.right - 16, card.bottom - 10), 4, setOf(0, 2), tr("shared"), c.shared)
    }

    /** Look up, update and add: yes. Unlock and the rest of the vault: no. */
    fun shareLimits() {
        disc(40f, 62f, 22f, c.soft)
        icon(icons.search, Rect(29f, 51f, 51f, 73f))
        // A pencil: its body and tip.
        disc(100f, 62f, 22f, c.soft)
        line(seg(93f, 69f, 106f, 56f), w = 4f); line(seg(90f, 72f, 92f, 70f), w = 2f)
        disc(160f, 62f, 22f, c.soft)
        line(seg(150f, 62f, 170f, 62f), w = 3f); line(seg(160f, 52f, 160f, 72f), w = 3f)
        for (x in listOf(224f, 284f)) {
            disc(x, 62f, 22f, c.dim.copy(alpha = 0.35f))
            if (x == 224f) lock(Rect(x - 10, 52f, x + 10, 72f), c.dim)
            else {
                d.drawOval(c.dim, Offset(x - 12, 55f), Size(24f, 14f), style = stroke(2f))
                disc(x, 62f, 3.5f, c.dim)
            }
            line(seg(x - 15, 77f, x + 15, 47f), c.error)
        }
        labels(tr("Look up") to 40f, tr("Update") to 100f, tr("Add") to 160f, tr("Unlock") to 224f, tr("The rest") to 284f, y = 112f)
    }

    /** The owner shows the share code; the other phone scans it; a tick. */
    fun shareCode() {
        val ps = phone(20f, 20f, 56f)
        qr(ps.center.x - 18, ps.center.y - 18, 36f)
        step(90f, 66f, 120f, 66f)
        val other = phone(130f, 20f, 56f)
        line(seg(other.left + 4, other.center.y, other.right - 4, other.center.y))
        step(200f, 66f, 230f, 66f)
        disc(266f, 66f, 22f, c.shared.copy(alpha = 0.18f))
        line(seg(255f, 66f, 263f, 74f, 277f, 58f), c.shared, 3f)
        labels(tr("Show share code") to 48f, tr("They scan") to 158f, tr("Shared") to 266f, y = 134f)
    }
}
