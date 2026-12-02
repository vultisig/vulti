// "Scan card" in the card form (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes
// and SSH keys"): Vulti's own camera (PhotoCamera, as "+, Take Photo"; the
// photo stays in memory) and Tesseract on the device (CardOcr: two passes,
// the bundled model; no network). The values read go into the form for the user to check;
// nothing is saved. The CVV is never read.
package com.vulti.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vulti.app.CardOcr
import com.vulti.app.CardScan
import com.vulti.app.PhotoCamera
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Material "PhotoCamera". */
private val CameraIcon: ImageVector =
    ImageVector.Builder(name = "Camera", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes("M12,12m-3.2,0a3.2,3.2 0,1 1,6.4 0a3.2,3.2 0,1 1,-6.4 0"), fill = SolidColor(Color.Black))
        .addPath(addPathNodes("M9,2L7.17,4H4c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2h-3.17L15,2H9zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5z"), fill = SolidColor(Color.Black))
        .build()

internal const val SCAN_CHECK = "Check the details, then add the CVV"
internal const val SCAN_FAILED = "Couldn't read the card. Type it in instead."

/** Scan card in one form: the camera up, reading, and the line after. */
internal class ScanCardState(private val scope: CoroutineScope, private val context: android.content.Context) {
    var scanning by mutableStateOf(false)
    var reading by mutableStateOf(false)
    var note by mutableStateOf<String?>(null)

    /** The photo's text, read on the device, then [onFound] with what was found. */
    fun read(jpeg: ByteArray, rotation: Int, onFound: (CardScan.Found) -> Unit) {
        scanning = false
        reading = true
        scope.launch {
            val found = CardScan.read(cardText(context, jpeg, rotation))
            reading = false
            note = if (found.isEmpty) SCAN_FAILED else SCAN_CHECK
            if (!found.isEmpty) onFound(found)
        }
    }
}

@Composable
internal fun rememberScanCard(key: Any): ScanCardState {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember(key) { ScanCardState(scope, context) }
}

/** The button at the top of the card form, and the line under it after a scan. */
@Composable
internal fun ScanCardButton(s: ScanCardState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { s.note = null; s.scanning = true }, enabled = !s.reading, modifier = Modifier.fillMaxWidth()) {
            if (s.reading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(CameraIcon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Scan card")
        }
        s.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The camera in place of the form; Back (or Close) returns to it. */
@Composable
internal fun ScanCardCamera(s: ScanCardState, onFound: (CardScan.Found) -> Unit) {
    BackHandler { s.scanning = false }
    PhotoCamera(
        LocalLifecycleOwner.current,
        onPhoto = { jpeg, rotation -> s.read(jpeg, rotation, onFound) },
        onDenied = { s.scanning = false; s.note = SCAN_FAILED },
    )
}

/** The lines of text in a photo, read on the device (CardOcr). */
private suspend fun cardText(context: android.content.Context, jpeg: ByteArray, rotation: Int): List<String> =
    withContext(Dispatchers.Default) { CardOcr.lines(context, jpeg, rotation) }
