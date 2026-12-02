// The Wi-Fi form and detail (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"). Scan: a join-network QR code (the camera, or a picture such as a
// screenshot of a "Share Wi-Fi" code) read by the core's wifiFromQr into the
// form; nothing is saved until Save. Use current network (Add only): the name
// of the network the phone is on; Android gives it only with location
// permission and Location on, and never gives the password. Join (detail):
// the system's "Save this network?" sheet, which WEP networks cannot use.
package com.vulti.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vulti.app.QrScanner
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.wifiFromQr

internal const val NOT_WIFI = "That isn't a Wi-Fi code."
internal const val NO_SSID = "Couldn't read the network name. Turn on Location and try again."
internal const val NO_LOCATION = "Allow Location (Precise) to read the network name."
internal const val NOT_ON_WIFI = "The phone isn't on Wi-Fi."

/** Scan and Use current network in one Wi-Fi form: the camera up, and the line under the buttons. */
internal class WifiFormState {
    var scanning by mutableStateOf(false)
    var reading by mutableStateOf(false)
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

/**
 * The buttons at the top of the Wi-Fi form, and the line under them: Scan,
 * and on Add, Use current network (which asks for location only when tapped).
 */
@Composable
internal fun WifiFormButtons(s: WifiFormState, adding: Boolean, onNetworkName: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val read = {
        s.reading = true
        scope.launch {
            val name = currentSsid(context)
            s.reading = false
            when {
                name == null -> s.note = NOT_ON_WIFI
                name.isEmpty() -> s.note = NO_SSID
                else -> { s.note = null; onNetworkName(name) }
            }
        }
        Unit
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) read() else s.note = NO_LOCATION
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { s.note = null; s.scanning = true }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.QrScan, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Scan")
        }
        if (adding) TextButton(
            onClick = {
                s.note = null
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) read()
                // Android 12 and later ask for both together, and give the name only for fine.
                else permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            },
            enabled = !s.reading,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (s.reading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(Icons.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Use current network")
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
 * The name of the Wi-Fi network the phone is on: null when it is on none,
 * empty when Android will not say (no location permission, or Location off).
 * The callback with FLAG_INCLUDE_LOCATION_INFO is the only way to the name
 * on Android 12 and later (the app's minimum), so there is no WifiManager path.
 */
private suspend fun currentSsid(context: Context): String? {
    val location = context.getSystemService(LocationManager::class.java)
    if (location?.isLocationEnabled != true) return ""
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    val info = withTimeoutOrNull(3000) {
        suspendCancellableCoroutine<WifiInfo?> { cont ->
            val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val wifi = caps.transportInfo as? WifiInfo ?: return
                    runCatching { cm.unregisterNetworkCallback(this) }
                    if (cont.isActive) cont.resumeWith(Result.success(wifi))
                }
            }
            try {
                cm.registerNetworkCallback(request, callback)
            } catch (e: Exception) {
                cont.resumeWith(Result.success(null))
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
        }
    } ?: return null
    return ssidName(info.ssid)
}

/** WifiInfo's SSID without its quotes; empty for Android's "<unknown ssid>". */
internal fun ssidName(raw: String?): String {
    val s = raw?.trim() ?: return ""
    if (s.isEmpty() || s == WifiManager.UNKNOWN_SSID) return ""
    return if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) s.substring(1, s.length - 1) else s
}

/**
 * The suggestion Join hands to Android for [item]: a WPA2 passphrase for
 * WPA, open for None. Null for WEP (suggestions cannot carry it), for a
 * network with no name, and for a password Android would not take.
 */
internal fun joinSuggestion(item: Item): WifiNetworkSuggestion? {
    val ssid = item.fields["ssid"].orEmpty()
    if (ssid.isEmpty()) return null
    return runCatching {
        val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
        when (item.fields["security"] ?: "WPA") {
            "WPA" -> b.setWpa2Passphrase(item.fields["password"].orEmpty())
            "None" -> b
            else -> return null
        }.build()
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
        val codes = r.data?.getIntArrayExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST) ?: return@rememberLauncherForActivityResult
        val code = codes.firstOrNull() ?: return@rememberLauncherForActivityResult
        val text = when (code) {
            Settings.ADD_WIFI_RESULT_SUCCESS, Settings.ADD_WIFI_RESULT_ALREADY_EXISTS -> "Saved $name"
            else -> "Couldn't save $name"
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
                Toast.makeText(context, "This phone can't add networks from apps", Toast.LENGTH_SHORT).show()
            }
        },
        modifier = modifier,
    ) {
        Icon(Icons.Wifi, contentDescription = null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Join")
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
            Text("Show QR")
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
                    Text("Scan with the camera to join", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = { qr = false }) { Text("Done") } },
        )
    }
}
