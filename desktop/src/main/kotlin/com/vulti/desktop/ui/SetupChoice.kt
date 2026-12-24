// "Choose your setup" (docs/APP-UI.md "Adding a vault"), Add vault's first
// step: each setup drawn as its devices and keys joined by "+", with what it
// means under them, this computer first in each. A tap goes on to the name.
// 3 devices is the recommended one, in gold. A watch pairs with a phone, so
// that setup is not here.
package com.vulti.desktop.ui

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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import com.vulti.desktop.core.ONE_DEVICE_LINE
import com.vulti.desktop.core.THREE_DEVICES_LINE
import com.vulti.desktop.core.TWO_DEVICES_LINE
import com.vulti.engine.tr
import com.vulti.engine.shown
import com.vulti.engine.say

/** One setup: the devices it means, its pictures, and what they say aloud. */
private class Setup(val devices: Int, val icons: List<ImageVector>, private val en: String) {
    val spoken: String get() = say(en)
}

private val setups = listOf(
    Setup(1, listOf(Icons.Computer, Icons.Key, Icons.QrCode), shown("This computer, a picture key and a QR code")),
    Setup(2, listOf(Icons.Computer, Icons.Phone, Icons.Key), shown("This computer, a phone and an emergency key")),
    Setup(3, listOf(Icons.Computer, Icons.Phone, Icons.Phone), shown("This computer and two phones")),
)

/** What a setup means. */
private fun setupLine(devices: Int): String = when (devices) {
    1 -> ONE_DEVICE_LINE
    2 -> TWO_DEVICES_LINE
    else -> THREE_DEVICES_LINE
}

@Composable
fun SetupChoice(onPick: (Int) -> Unit) {
    Column(Modifier.widthIn(max = 400.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        setups.forEach { s -> SetupRow(s) { onPick(s.devices) } }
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
private fun SetupRow(s: Setup, pick: () -> Unit) {
    val recommended = s.devices == 3
    val shape = RoundedCornerShape(14.dp)
    val gold = MaterialTheme.colorScheme.primary
    Box(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (recommended) gold.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface)
            .border(if (recommended) 2.dp else 1.dp, if (recommended) gold else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape)
            .clickable(role = Role.Button, onClick = pick).testTag("setup-${s.devices}")
            .clearAndSetSemantics { contentDescription = s.spoken + ". " + setupLine(s.devices) },
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pictures(s.icons, if (recommended) gold else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(setupLine(s.devices), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}
