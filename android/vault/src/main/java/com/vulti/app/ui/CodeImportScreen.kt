// Import codes (APP-UI.md "Importing one-time codes"): scan Google
// Authenticator transfer codes one after another, read a single otpauth://
// code from a picture, or choose an Aegis / 2FAS / otpauth export, then place
// each code onto a login or a new one. Nothing is saved until Import.
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.vulti.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vulti.app.QrScanner
import com.vulti.engine.CodeImport
import com.vulti.engine.CodeSite
import com.vulti.engine.shownSite
import uniffi.vulti_ffi.CodePlacement
import uniffi.vulti_ffi.CodeSkipReason
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Totp
import com.vulti.engine.trn
import com.vulti.engine.tr


private fun skipReason(r: CodeSkipReason) = when (r) {
    CodeSkipReason.COUNTER -> tr("A counter-based (HOTP) code — set it up by hand.")
    CodeSkipReason.OTHER_KIND -> tr("Steam or another kind Vulti can't make codes for.")
    CodeSkipReason.UNREADABLE -> tr("Its secret or settings couldn't be read.")
}

/** How one existing login reads in a picker: its site, then its account. */
private fun loginName(entries: List<Entry>, id: String): String {
    val e = entries.firstOrNull { it.id == id } ?: return dash
    val host = shownSite(e.host).ifEmpty { dash }
    return if (e.username.isEmpty()) host else "$host · ${e.username}"
}

/**
 * The code-import page. With nothing gathered yet it offers Scan codes,
 * Choose an export file, and reads a single code from a picture; once codes
 * are in, each shows where it will go, with a picker when several logins fit.
 */
@Composable
internal fun CodeImportScreen(view: CodeImportView?, entries: List<Entry>, a: Actions) {
    var scanning by rememberSaveable { mutableStateOf(false) }
    val choice = remember { mutableStateMapOf<Int, String>() }
    val gathered = view?.gathered
    // The camera, full-page, while scanning: each code is gathered and Done returns to the list.
    if (view != null && scanning && view.imported == null) {
        CodeScanCamera(gathered?.codes?.size ?: 0, onCode = { a.scanCode(it) }, onDone = { scanning = false })
        return
    }
    Scaffold(topBar = { TopAppBar(title = { Text(tr("Import codes")) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        if (view == null || gathered == null) return@Scaffold
        val imported = view.imported
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (imported != null) {
                item {
                    Row(Modifier.padding(horizontal = 24.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.CheckCircle, contentDescription = null, tint = linkedGreen)
                        Spacer(Modifier.width(12.dp))
                        Text(trn(imported, "Imported {0} codes"), style = MaterialTheme.typography.titleMedium)
                    }
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Primary(tr("Done"), { a.back() })
                    }
                }
                return@LazyColumn
            }
            val plan = CodeImport.placements(entries, gathered.codes)
            item(key = "choose") {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.QrScan, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp)); Text(tr("Scan codes"))
                    }
                    OutlinedButton(onClick = { a.pickCodeExport() }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp)); Text(tr("Choose an export file"))
                    }
                    view.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                    if (gathered.batchIncomplete) Text(
                        tr("Keep scanning — some of Google's export codes are still missing."),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (gathered.codes.isEmpty() && gathered.skipped.isNotEmpty())
                        Text(tr("No time-based codes were found."), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (gathered.codes.isNotEmpty()) {
                item(key = "toimport") { SectionHeader(tr("To import")) }
                itemsIndexed(gathered.codes, key = { i, _ -> "c$i" }) { i, code ->
                    ListItem(
                        headlineContent = { Text(code.issuer.ifEmpty { tr("Code") }) },
                        supportingContent = if (code.account.isEmpty()) null else ({ Text(code.account) }),
                        trailingContent = { CodeDestination(i, code, plan, entries, choice) },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                item(key = "import") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                        Primary(if (view.busy) tr("Importing…") else tr("Import"), { a.confirmCodeImport(choice.toMap()) }, enabled = !view.busy)
                    }
                }
            }
            if (gathered.skipped.isNotEmpty()) {
                item(key = "skippedHead") { SectionHeader(tr("Not imported")) }
                itemsIndexed(gathered.skipped, key = { i, _ -> "s$i" }) { _, s ->
                    ListItem(
                        headlineContent = { Text(listOf(s.issuer, s.account).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { tr("Code") }) },
                        supportingContent = { Text(skipReason(s.reason), style = MaterialTheme.typography.bodySmall) },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
            }
        }
    }
}

/** Where one code will go: fixed for a match or a new login, a menu when several logins fit or the match already has a code. */
@Composable
private fun CodeDestination(i: Int, code: Totp, plan: List<CodePlacement>, entries: List<Entry>, choice: MutableMap<Int, String>) {
    when (val place = plan.getOrElse(i) { CodePlacement.NewLogin("") }) {
        is CodePlacement.AlreadyThere -> Text(tr("Already in Vulti"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        is CodePlacement.Attach -> DestinationText(tr("Add to"), loginName(entries, place.entryId))
        is CodePlacement.NewLogin -> DestinationText(tr("New login"), CodeSite.of(code.issuer).ifEmpty { dash })
        is CodePlacement.Place -> {
            val options = CodeImport.offered(entries, plan, choice, i) + ""
            // As Import has it: a new login until the user picks.
            val picked = choice[i]?.takeIf { it in options } ?: ""
            fun label(id: String) = if (id.isEmpty()) tr("New login") else loginName(entries, id)
            var open by remember { mutableStateOf(false) }
            Box {
                Row(Modifier.clickable { open = true }, verticalAlignment = Alignment.CenterVertically) {
                    Text(label(picked), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Icon(Icons.Chevron, contentDescription = tr("Choose"), modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    options.forEach { id ->
                        DropdownMenuItem(text = { Text(label(id)) }, onClick = { choice[i] = id; open = false },
                            trailingIcon = { if (id == picked) Icon(Icons.Check, contentDescription = tr("Selected")) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationText(label: String, value: String) {
    Column(horizontalAlignment = Alignment.End) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * The QR camera, full-page, for scanning Google transfer codes one after
 * another: each read goes to [onCode] (repeats of one code are ignored by the
 * gather), a Choose image button reads one from a picture, and Done (or Back)
 * returns to the list. [count] is how many codes are gathered so far.
 */
@Composable
private fun CodeScanCamera(count: Int, onCode: (String) -> Unit, onDone: () -> Unit) {
    BackHandler { onDone() }
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    androidx.compose.runtime.LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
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
        GalleryButton(Modifier.align(Alignment.BottomStart).padding(12.dp), onCode)
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (count == 0) tr("Point at each code") else trn(count, "Gathered {0} codes"),
                color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onDone) { Text(tr("Done")) }
        }
    }
}
