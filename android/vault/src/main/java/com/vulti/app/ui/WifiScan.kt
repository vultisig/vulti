// The Wi-Fi form and detail (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"). Scan: a join-network QR code (the camera, or a picture such as a
// screenshot of a "Share Wi-Fi" code) read by the core's wifiFromQr into the
// form; nothing is saved until Save. The app asks for no location, so it
// never reads the name of the network the phone is on. Join (detail): the
// system's "Save this network?" sheet, which WEP networks cannot use.
package com.vulti.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiNetworkSuggestion
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vulti.app.QrScanner
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.wifiFromQr
import com.vulti.engine.tr

internal val NOT_WIFI: String get() = tr("That isn't a Wi-Fi code.")

/** Scan in one Wi-Fi form: the camera up, and the line under the button. */
internal class WifiFormState {
    var scanning by mutableStateOf(false)
    var note by mutableStateOf<String?>(null)
}

@Composable
internal fun rememberWifiForm(key: Any): WifiFormState = remember(key) { WifiFormState() }

/**
 * The network a scanned code describes, or null (and [WifiFormState.note]
 * says so) when [text] is not a join-network code.
 */
internal fun WifiFormState.network(text: String): Item? {
    scanning = false
    val item = wifiFromQr(text)
    note = if (item == null) NOT_WIFI else null
    return item
}

/** The Scan button at the top of the Wi-Fi form, and the line under it. */
@Composable
internal fun WifiFormButtons(s: WifiFormState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { s.note = null; s.scanning = true }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.QrScan, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("Scan"))
        }
        s.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The QR camera in place of the form, with Choose image over it; Back (or
 * Close) returns to the form. The first code read goes to [onCode].
 */
@Composable
internal fun WifiScanCamera(s: WifiFormState, onCode: (String) -> Unit) {
    BackHandler { s.scanning = false }
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    Box(Modifier.fillMaxSize()) {
        if (granted) AndroidView(
            factory = { ctx ->
                val pv = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
                val sc = QrScanner(ctx, owner, pv, accept = { true }, onCode = onCode)
                pv.tag = sc
                pv.post { sc.start() }
                pv
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { pv -> (pv.tag as? QrScanner)?.stop() },
        )
        // A screenshot of a "Share Wi-Fi" code works too, with or without the camera.
        GalleryButton(Modifier.align(Alignment.BottomStart).padding(12.dp), onCode)
    }
}

/**
 * The suggestion Join hands to Android for [item]: a WPA2 passphrase when it
 * has a password (a WPA3 network takes it too), open when it has none. Null
 * for a network with no name, and for a password Android would not take.
 */
internal fun joinSuggestion(item: Item): WifiNetworkSuggestion? {
    val ssid = item.fields["ssid"].orEmpty()
    if (ssid.isEmpty()) return null
    return runCatching {
        val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
        val password = item.fields["password"].orEmpty()
        (if (password.isEmpty()) b else b.setWpa2Passphrase(password)).build()
    }.getOrNull()
}

/**
 * Join: Android's own "Save this network?" sheet for [suggestion]. Saved (or
 * already saved) says so; Cancel there says nothing.
 */
@Composable
internal fun JoinButton(suggestion: WifiNetworkSuggestion, name: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val codes = r.data?.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST) ?: return@rememberLauncherForActivityResult
        val code = codes.firstOrNull() ?: return@rememberLauncherForActivityResult
        val text = when (code) {
            Settings.ADD_WIFI_RESULT_SUCCESS, Settings.ADD_WIFI_RESULT_ALREADY_EXISTS -> tr("Saved {0}", name)
            else -> tr("Couldn't save {0}", name)
        }
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }
    OutlinedButton(
        onClick = {
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(suggestion))
            try {
                launcher.launch(intent)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, tr("This phone can't add networks from apps"), Toast.LENGTH_SHORT).show()
            }
        },
        modifier = modifier,
    ) {
        Icon(Icons.Wifi, contentDescription = null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(tr("Join"))
    }
}

/**
 * A Wi-Fi network's Show QR and Join (APP-UI.md "Cards, IDs, Wi-Fi, notes
 * and SSH keys"), on its detail and on its card in a locked Get. Show QR
 * opens the standard join code; Join is there when Android can add it.
 */
@Composable
internal fun WifiActions(item: uniffi.vulti_ffi.Item, title: String) {
    var qr by remember { mutableStateOf(false) }
    val join = remember(item) { joinSuggestion(item) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = { qr = true }) {
            Icon(Icons.QrScan, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("Show QR"))
        }
        if (join != null) JoinButton(join, item.fields["ssid"] ?: title)
    }
    if (qr) {
        // The standard join code: it carries the password in the clear to whoever sees the screen.
        AlertDialog(
            onDismissRequest = { qr = false },
            title = { Text(item.fields["ssid"] ?: title) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    uniffi.vulti_ffi.wifiQr(item)?.let { QrCard(it) }
                    Text(tr("Scan with the camera to join"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = { qr = false }) { Text(tr("Done")) } },
        )
    }
}
