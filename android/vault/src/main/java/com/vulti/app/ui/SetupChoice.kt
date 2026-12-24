// "Choose your setup" (docs/APP-UI.md "Adding a vault"), Add vault's first
// step: each setup drawn as its devices and keys joined by "+", with what it
// means under them. A tap goes on to the name. 3 devices is the recommended
// one, in gold. The watch (a co-signer, SPEC.md 6.35) can be
// tapped where one is paired.
package com.vulti.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vulti.engine.say
import com.vulti.engine.shown
import com.vulti.engine.tr

/** Under the setups: what the chosen one means. */
private val THREE_DEVICES_LINE: String get() = tr("Recommended. Any two of them open the vault")
private val TWO_DEVICES_LINE: String get() = tr("Plus an emergency key, if a device is lost")
private val WATCH_LINE: String get() = tr("Your watch opens the vault when it's near. The code is for when it can't")
private val ONE_DEVICE_LINE: String get() = tr("Use the code or the key each time you open the vault")

/** One setup: the devices it means (0: this one with a watch), its pictures, and what they say aloud. */
private class Setup(val devices: Int, val icons: List<ImageVector>, private val en: String) {
    val spoken: String get() = say(en)
}

/** This phone is drawn first in each. */
private val setups = listOf(
    Setup(1, listOf(Icons.Phone, Icons.Key, Icons.QrCode), shown("This device, a picture key and a QR code")),
    Setup(0, listOf(Icons.Phone, Icons.Watch, Icons.QrCode), shown("This device, a watch and a QR code")),
    Setup(2, listOf(Icons.Phone, Icons.Phone, Icons.Key), shown("Two devices and an emergency key")),
    Setup(3, listOf(Icons.Phone, Icons.Computer, Icons.Phone), shown("This phone, a computer and another phone")),
)

/** What a setup means. */
private fun setupLine(devices: Int): String = when (devices) {
    0 -> WATCH_LINE
    1 -> ONE_DEVICE_LINE
    2 -> TWO_DEVICES_LINE
    else -> THREE_DEVICES_LINE
}

@Composable
fun SetupChoice(watch: Boolean, onPick: (Int) -> Unit) {
    Column(Modifier.widthIn(max = 400.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        setups.forEach { s -> SetupRow(s, soon = s.devices == 0 && !watch) { onPick(s.devices) } }
    }
}

/** The pictures of the setup with [devices] devices, over the name being typed for it. */
@Composable
fun SetupPictures(devices: Int) {
    setups.firstOrNull { it.devices == devices }?.let { Pictures(it.icons, MaterialTheme.colorScheme.primary) }
}

/** A setup's pictures joined by "+". */
@Composable
private fun Pictures(icons: List<ImageVector>, tint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        icons.forEachIndexed { i, icon ->
            if (i > 0) Icon(Icons.Add, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(icon, null, Modifier.size(30.dp), tint = tint)
        }
    }
}

/** One setup to tap: its pictures over its line; the recommended one is gold. */
@Composable
private fun SetupRow(s: Setup, soon: Boolean, pick: () -> Unit) {
    val recommended = s.devices == 3
    val shape = RoundedCornerShape(14.dp)
    val gold = MaterialTheme.colorScheme.primary
    Box(
        Modifier.fillMaxWidth().alpha(if (soon) 0.55f else 1f).clip(shape)
            .background(if (recommended) gold.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface)
            .border(if (recommended) 2.dp else 1.dp, if (recommended) gold else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape)
            .clickable(enabled = !soon, role = Role.Button, onClick = pick)
            .clearAndSetSemantics { contentDescription = s.spoken + ". " + setupLine(s.devices) + if (soon) ". " + tr("Needs a paired watch") else "" },
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pictures(s.icons, if (recommended) gold else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(setupLine(s.devices), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        if (soon) Text(tr("No watch"), Modifier.align(Alignment.TopEnd).padding(10.dp).clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
