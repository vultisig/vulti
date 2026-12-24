// Vulti in the share sheet: a browser (or any app) shares a page's address
// as text. Shows the site and two choices. Get is the Get flow for exactly
// that site, as Fill does it (biometrics, one quick-store lookup, the same
// rate limit), with the login shown to copy from instead of being filled.
// New login opens the app's Add form with the site and, as the login page,
// the shared address cut down to scheme, host and path (SPEC.md 6.20).
package com.vulti.app

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.vulti.app.ui.VultiTheme
import com.vulti.engine.nowSeconds
import com.vulti.engine.sharedAddress
import com.vulti.engine.siteToHost
import com.vulti.engine.tooManyTries
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.totpCode
import java.util.concurrent.Executors
import com.vulti.engine.tr

class ShareActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    /** This run: it belongs to the vault in front when it began (as FillActivity's). */
    private var flow: com.vulti.engine.OutsideFlow? = null

    private sealed class Step {
        object Choose : Step()
        /** One line and Close: "None found", "Too many tries. …". */
        data class Message(val text: String) : Step()
        data class Found(val logins: List<Credential>) : Step()
    }

    private var step by mutableStateOf<Step>(Step.Choose)
    private var copied by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Shows a login to copy from: kept out of screenshots and recents, like the other secret screens.
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)
        val address = text?.let { sharedAddress(it) }
        val site = address?.let { siteToHost(it) }
        if (savedInstanceState != null) { finish(); return }
        val controller = Controller.get(this)
        flow = controller.beginOutside()
        // Files (share sheet, or Open with): into the app, which adds them once unlocked.
        val files = sharedFiles(intent)
        if (files.isNotEmpty()) {
            val clip = android.content.ClipData.newRawUri("", files[0]).apply { files.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
            val open = Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_FILES_TOKEN, FilesHandoff.put(files))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            open.clipData = clip
            startActivity(open)
            finish()
            return
        }
        if (address == null || site == null) step = Step.Message(tr("Vulti works with a web page's address."))
        else if (!(controller.isUnlocked || controller.hasVault())) step = Step.Message(tr("No vault on this device"))
        setContent {
            VultiTheme {
                when (val s = step) {
                    Step.Choose -> Choose(site ?: "", get = { get(controller, site ?: "") },
                        add = { newLogin(site ?: "", address ?: "") })
                    is Step.Message -> AlertDialog(onDismissRequest = ::finish, title = { Text("Vulti") }, text = { Text(s.text) },
                        confirmButton = { TextButton(onClick = ::finish) { Text(tr("Close")) } })
                    is Step.Found -> Found(site ?: "", s.logins)
                }
            }
        }
    }

    @Composable
    private fun Choose(site: String, get: () -> Unit, add: () -> Unit) {
        AlertDialog(
            onDismissRequest = ::finish,
            title = { Text(site) },
            text = { Text(tr("Get finds the login saved for this site. New login saves one for it.")) },
            confirmButton = { TextButton(onClick = get) { Text(tr("Get")) } },
            dismissButton = {
                Row {
                    TextButton(onClick = ::finish) { Text(tr("Cancel")) }
                    TextButton(onClick = add) { Text(tr("New login")) }
                }
            },
        )
    }

    /** The login(s) for the site, each value with Copy. A copy is marked sensitive and cleared after a minute (Clip). */
    @Composable
    private fun Found(site: String, logins: List<Credential>) {
        AlertDialog(
            onDismissRequest = ::finish,
            title = { Text(site) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Recent as a group of its own, then a space and the rest under "All" (APP-UI.md "Recent groups").
                    val grouped = logins.any { it.recent } && logins.any { !it.recent }
                    val ordered = logins.sortedByDescending { it.recent }
                    ordered.forEachIndexed { i, c ->
                        val firstOfRest = grouped && !c.recent && (i == 0 || ordered[i - 1].recent)
                        if (grouped && i == 0) com.vulti.app.ui.RecentGroupHeader(true)
                        if (firstOfRest) com.vulti.app.ui.RecentGroupHeader(false, Modifier.padding(top = com.vulti.app.ui.RECENT_GROUP_GAP))
                        else if (i > 0) HorizontalDivider()
                        if (c.recent && !grouped) Row(verticalAlignment = Alignment.CenterVertically) {
                            com.vulti.app.ui.RecentMark()
                            Text(tr("Recent"), Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        if (c.username.isNotEmpty()) CopyRow(tr("Username"), c.username, tr("Copy username"), tr("Username copied. It leaves the clipboard after a minute.")) { c.username }
                        if (c.password.isNotEmpty()) CopyRow(tr("Password"), "••••••••••", tr("Copy password"), tr("Password copied. It leaves the clipboard after a minute.")) { c.password }
                        c.totp?.let { t ->
                            // The code as it is when Copy is tapped.
                            CopyRow(tr("One-time code"), "••••••", tr("Copy one-time code"), tr("One-time code copied. It leaves the clipboard after a minute.")) { try { totpCode(t, nowSeconds().toULong()).code } catch (e: Exception) { "" } }
                        }
                    }
                    Text(copied.ifEmpty { tr("A copy leaves the clipboard after a minute.") },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = ::finish) { Text(tr("Done")) } },
        )
    }

    @Composable
    private fun CopyRow(label: String, shown: String, copy: String, done: String, value: () -> String) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(shown, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = {
                val v = value()
                if (v.isNotEmpty()) { Clip.copy(this@ShareActivity, v, secret = true); copied = done }
            }) { Icon(com.vulti.app.ui.Icons.Copy, contentDescription = copy, tint = MaterialTheme.colorScheme.primary) }
        }
    }

    /** As FillActivity: refused before the user check when there were too many lookups; then biometrics and one lookup. */
    private fun get(controller: Controller, site: String) {
        val flow = flow ?: return finish()
        val wait = flow.quick.waitSeconds()
        if (wait > 0) { step = Step.Message(tooManyTries(wait)); return }
        Biometrics.prompt(this, tr("Get {0}", site)) { ok ->
            if (!ok) return@prompt
            if (flow.gone) { step = Step.Message(tr("None found")); return@prompt }
            flow.quick.approved()
            io.execute {
                // While unlocked with a stale quick store, this approval also brings it up to date.
                try { if (flow.quick.isDirty) flow.quick.rebuildIfApproved() } catch (_: Exception) {}
                val found = try { flow.quick.lookup(site) } catch (e: Exception) { emptyList() }
                    .filter { it.password.isNotEmpty() || it.totp != null }
                runOnUiThread { step = if (found.isEmpty() || flow.gone) Step.Message(tr("None found")) else Step.Found(found) }
            }
        }
    }

    /** The app's Add form (a locked Add, or a normal save while unlocked), as a browser's save opens it. */
    private fun newLogin(site: String, address: String) {
        val token = SaveHandoff.put(SaveHandoff.Request(site, "", "", normalizeLoginUrl(address, site) ?: ""))
        startActivity(Intent(this, MainActivity::class.java).putExtra(EXTRA_SAVE_TOKEN, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    /** The files in a share or Open with; empty for a shared address. */
    @Suppress("DEPRECATION")
    private fun sharedFiles(i: Intent?): List<android.net.Uri> = when (i?.action) {
        Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
        Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
        Intent.ACTION_VIEW -> listOfNotNull(i.data?.takeIf { it.scheme == "content" || it.scheme == "file" })
        else -> emptyList()
    }.filter { it.scheme == "content" }


    override fun onStart() { super.onStart(); flow?.shown() }
    override fun onStop() { flow?.hidden(); super.onStop() }

    override fun onDestroy() {
        flow?.end()
        io.shutdown()
        super.onDestroy()
    }
}
