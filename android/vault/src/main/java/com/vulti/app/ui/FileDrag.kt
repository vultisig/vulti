// Drag a file onto a folder in the file explorer (docs/APP-UI.md "Files"):
// a file row lifts when dragged (a small ghost follows the pointer, the row
// dims), a folder row or the "‹" up one level lights up under it, and a
// drop there moves the file (the same as Move to). In-app only: a pointer
// gesture and the targets' bounds, not the system's drag and drop, so
// anything shared in from other apps works as before.
package com.vulti.app.ui

import com.vulti.engine.FileTree
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import uniffi.vulti_ffi.Entry
import kotlin.math.roundToInt

/** The file being dragged, where the pointer is (root coordinates), and where each drop target sits. */
internal class FileDrag {
    /** The dragged file's id; null when nothing is dragged. */
    var id by mutableStateOf<String?>(null)
        private set
    var label by mutableStateOf("")
        private set
    var pointer by mutableStateOf(Offset.Zero)
    /** The folder the file is in: dropping there does nothing. */
    private var from = ""
    /** Each target's folder and its bounds in the root (a plain map: written during layout). */
    val targets = HashMap<String, Rect>()

    /** The folder under the pointer, if a drop there would move the file. */
    val hover: String?
        get() = if (id == null) null else targets.entries.firstOrNull { it.key != from && it.value.contains(pointer) }?.key

    fun start(e: Entry, at: Offset) {
        id = e.id; label = FileTree.label(e).ifEmpty { dash }; from = FileTree.folder(e).orEmpty(); pointer = at
    }

    /** Ends the drag: the folder to move to, or null to leave the file where it is. */
    fun end(): String? = hover.also { id = null }
}

/** A folder row or the "‹" up one level: a file dropped here goes into [folder]. Lit while a drag is over it. */
internal fun Modifier.dropTarget(folder: String, drag: FileDrag): Modifier = composed {
    val tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    DisposableEffect(folder, drag) { onDispose { drag.targets.remove(folder) } }
    onGloballyPositioned { drag.targets[folder] = it.boundsInRoot() }
        // Over the row's own background, which would hide a tint behind it.
        .drawWithContent { drawContent(); if (drag.hover == folder) drawRect(tint) }
}

/**
 * A file row that can be dragged onto a folder: [longPress] (touch) lifts it
 * after a long press so the list still scrolls; else a press and a small
 * move (the mouse), so a click still opens it. [onHold]: a long press let go
 * without moving (the row's menu). The row dims while it is dragged.
 */
internal fun Modifier.fileDrag(e: Entry, drag: FileDrag, longPress: Boolean, onDrop: (String) -> Unit, onHold: () -> Unit = {}): Modifier = composed {
    val origin = remember { arrayOf(Offset.Zero) }
    val moved = remember { floatArrayOf(0f) }
    onGloballyPositioned { origin[0] = it.positionInRoot() }
        .pointerInput(e.id, longPress) {
            val start = { at: Offset -> moved[0] = 0f; drag.start(e, origin[0] + at) }
            val end = {
                val to = drag.end()
                if (to != null) onDrop(to) else if (longPress && moved[0] < 12f) onHold()
            }
            val cancel = { drag.end(); Unit }
            // Where the pointer is, not a sum of steps: the first step leaves out the touch slop.
            if (longPress) detectDragGesturesAfterLongPress(start, end, cancel) { c, d ->
                c.consume(); moved[0] += d.getDistance(); drag.pointer = origin[0] + c.position
            } else detectDragGestures(start, end, cancel) { c, d ->
                c.consume(); moved[0] += d.getDistance(); drag.pointer = origin[0] + c.position
            }
        }
        .graphicsLayer { alpha = if (drag.id == e.id) 0.4f else 1f }
}

/**
 * Holds the explorer (the top row and the list) and draws the dragged file's
 * ghost over it, beside the pointer.
 */
@Composable
internal fun FileDragHost(drag: FileDrag, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.onGloballyPositioned { origin = it.positionInRoot() }) {
        content()
        if (drag.id != null) {
            Row(
                Modifier.offset { IntOffset((drag.pointer.x - origin.x + 14).roundToInt(), (drag.pointer.y - origin.y - 22).roundToInt()) }
                    .shadow(8.dp, RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp).widthIn(max = 260.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FileIcon()
                Spacer(Modifier.width(10.dp))
                Text(drag.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
