// Debug builds only (src/debug): every screen from made-up, in-memory data,
// to look at the UI without a vault or another device. It never creates the
// Controller, so it never reads or writes the store, the keys or the network.
//
//   adb shell am start -n com.vulti.app/.DemoActivity --es demo list
//
// See android/README.md for the screen names. Buttons work within the demo
// (open a login, sort, add, lock, ...) on the made-up data only.
package com.vulti.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.vulti.app.ui.Actions
import com.vulti.app.ui.NoneFoundDialog
import com.vulti.app.ui.UiState
import com.vulti.app.ui.VultiApp
import com.vulti.engine.Sort
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution

class DemoActivity : ComponentActivity(), Detached {
    private var state by mutableStateOf(UiState(Screen.Home()))
    private val stack = ArrayDeque<Screen>()
    private var scanner: QrScanner? = null
    private var name = "list"

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Made-up data only, so it may show over the lock screen: the UI can be checked on a locked phone.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        load(intent)
        setContent {
            when (name) {
                "fill-none" -> NoneFoundDialog(onDone = ::finish)
                else -> VultiApp(state, actions) { modifier ->
                    AndroidView(
                        factory = { ctx -> PreviewView(ctx).also { pv -> pv.post { camera(pv) } } },
                        modifier = modifier,
                        onRelease = { scanner?.stop(); scanner = null },
                    )
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (!actions.back()) finish() }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        load(intent)
    }

    /** The live preview only (codes it sees are ignored); black without the camera permission. */
    private fun camera(pv: PreviewView) {
        if (scanner != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        scanner = QrScanner(this, this, pv) {}.also { it.start() }
    }

    private fun load(intent: Intent?) {
        name = intent?.getStringExtra("demo") ?: "list"
        stack.clear()
        state = demoState(name)
        // The screens a demo screen was opened from, for back.
        when (state.screen) {
            is Screen.Detail, is Screen.Edit, Screen.Pending, Screen.SettingsPage -> stack.addLast(Screen.VaultList)
            is Screen.AddLocked -> stack.addLast(Screen.Home())
            else -> {}
        }
    }

    private fun show(s: Screen) { state = state.copy(screen = s, openDialog = null) }
    private fun push(s: Screen) { stack.addLast(state.screen); show(s) }

    private val actions = object : Actions {
        override fun back(): Boolean {
            when (val s = state.screen) {
                is Screen.Home -> if (s.found != null || s.notFound != null || s.note != null) show(Screen.Home()) else return false
                Screen.VaultList -> return false
                else -> show(stack.removeLastOrNull() ?: return false)
            }
            return true
        }
        override fun home() { stack.clear(); show(Screen.Home()) }
        override fun cancel() { back() }
        override fun startScan() = push(Screen.Scan)
        override fun startUnlock() = push(Screen.VaultName)
        // "main" is the demo's one vault; any other name shows what a wrong name looks like.
        override fun unlock(name: String, error: (String) -> Unit) {
            val n = name.trim().lowercase()
            show(if (n == "main") Screen.ShowCode(DEMO_QR) else Screen.NoSuchVault(n))
        }
        override fun get(site: String) {
            val q = site.trim().lowercase()
            val found = fakeEntries().filter { it.host == q || it.host.endsWith(".$q") }
            show(if (found.isEmpty()) Screen.Home(notFound = q) else Screen.Home(found = Found(q, found.map { FoundLogin(it.host, it.username, it.password) })))
        }
        override fun openAddLocked(site: String) { stack.clear(); stack.addLast(Screen.Home()); show(Screen.AddLocked(site)) }
        override fun saveLocked(site: String, username: String, password: String, error: (String) -> Unit) {
            if (!site.contains('.')) return error("Not a site")
            stack.clear(); show(Screen.Home(note = "Saved. Joins the vault at next unlock."))
        }
        override fun openDetail(id: String) = push(Screen.Detail(id))
        override fun openEdit(id: String?) = push(Screen.Edit(id))
        override fun openPending() = push(Screen.Pending)
        override fun openSettings() = push(Screen.SettingsPage)
        override fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, error: (String) -> Unit) {
            if (!site.contains('.')) return error("Not a site")
            val now = System.currentTimeMillis().toULong() / 1000u
            val old = state.entries.firstOrNull { it.id == id }
            val e = old?.copy(host = site.trim(), username = username, password = password, notes = notes, quick = quick, updatedAt = now)
                ?: Entry("demo-${state.entries.size + 1}", site.trim(), username, password, notes, quick, now, now, false)
            state = state.copy(entries = state.entries.filter { it.id != e.id } + e)
            stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(e.id))
        }
        override fun delete(id: String) { state = state.copy(entries = state.entries.filter { it.id != id }); stack.clear(); show(Screen.VaultList) }
        override fun resolve(p: PendingSave, r: SaveResolution) {
            state = state.copy(pending = state.pending.filter { it.record != p.record })
            if (state.pending.isEmpty()) { stack.clear(); show(Screen.VaultList) }
        }
        override fun lock() { stack.clear(); state = demoState("home") }
        override fun setQuery(q: String) { state = state.copy(query = q) }
        override fun setSort(s: Sort) { state = state.copy(sort = s) }
        override fun setAutoLock(minutes: Int) { state = state.copy(autoLockMinutes = minutes) }
        override fun setMain(on: Boolean) { state = state.copy(isMain = on, hasMain = on) }
        override fun deleteVault() { stack.clear(); state = demoState(if (state.isMain) "home-novault" else "home") }
        override fun copy(text: String, secret: Boolean) {}
    }

    companion object {
        /** Looks like a real code; unlocks nothing. */
        private const val DEMO_QR = "VULTI1:demo-not-a-real-code-0123456789abcdef0123456789abcdef0123456789abcdef"

        private fun at(daysAgo: Int): ULong = (System.currentTimeMillis() / 1000 - daysAgo * 86_400L).toULong()

        fun fakeEntries(): List<Entry> = listOf(
            Entry("e1", "github.com", "sam.rivera", "correct-horse-battery-staple", "Recovery codes are in the safe.", true, at(400), at(3), false),
            Entry("e2", "bank.example.com", "sam.rivera@example.com", "Gz7!pQ2#vL9w", "", true, at(320), at(320), false),
            Entry("e3", "mail.example.org", "sam@example.org", "tide-lantern-41", "", true, at(250), at(12), false),
            Entry("e4", "news.ycombinator.com", "srivera", "aJ4kq9z", "", true, at(200), at(200), false),
            Entry("e5", "amazon.com", "sam.rivera@example.com", "orbit-maple-pencil-7", "", true, at(180), at(40), false),
            Entry("e6", "accounts.longsitename-insurance-provider.example.co.uk", "policyholder.sam.rivera.2019@example.com",
                "N0t-So-Short-Passw0rd-With-Lots-Of-Characters!", "Policy 44-1180-22. Renewal in March; call the broker first.", true, at(150), at(5), false),
            Entry("e7", "figma.com", "sam.rivera", "kite7-unfold", "", false, at(120), at(120), false),
            Entry("e8", "notion.so", "sam@example.org", "R3mind-me-l8r", "", true, at(90), at(1), false),
            Entry("e9", "electric.example.net", "acct 0044 1180", "watt-wise-99", "", true, at(60), at(60), false),
            Entry("e10", "wiki.example.org", "", "", "Shared door code for the office: ask Pat.", true, at(45), at(45), false),
            Entry("e11", "router.local.example", "admin", "LaRgE-RoUtEr-55", "", true, at(30), at(30), false),
            Entry("e12", "zoom.us", "sam.rivera@example.com", "meet-me-at-9", "", true, at(7), at(7), false),
        )

        fun fakePending(): List<PendingSave> = listOf(
            PendingSave("p1", "github.com", "sam.rivera", "new-github-pass", at(1), listOf("e1")),
            PendingSave("p2", "shop.example.com", "sam.rivera@example.com", "shop-pass-1", at(1), emptyList()),
        )

        fun unlocked(): UiState = UiState(
            screen = Screen.VaultList, entries = fakeEntries(), pending = emptyList(),
            linkedTo = "Sam's MacBook Air", syncedAtMs = System.currentTimeMillis() - 4 * 60_000,
            hasMain = true, vaultName = "main", isMain = true, deviceId = 2, keyStorage = "StrongBox",
        )

        fun demoState(name: String): UiState {
            val u = unlocked()
            val home = UiState(Screen.Home(), hasMain = true)
            return when (name) {
                "home-novault" -> UiState(Screen.Home())
                "home-novault-nowifi" -> UiState(Screen.Home(), onWifi = false)
                "name" -> UiState(Screen.VaultName)
                "no-such-vault" -> UiState(Screen.NoSuchVault("holiday"))
                "scan" -> UiState(Screen.Scan)
                "scan-nowifi" -> UiState(Screen.Scan, onWifi = false)
                "finding" -> UiState(Screen.Busy("Finding Mac"))
                "finding-phone" -> UiState(Screen.Busy("Finding Sam's MacBook Air"))
                "paired" -> UiState(Screen.Busy("Paired", "Now scan the Mac with your other phone", done = true))
                "creating" -> UiState(Screen.Busy("Creating vault"))
                "unlocking" -> UiState(Screen.Busy("Unlocking with Sam's MacBook Air"))
                "busy" -> UiState(Screen.Busy())
                "busy-nowifi" -> UiState(Screen.Busy("Finding Mac"), onWifi = false)
                "code" -> UiState(Screen.ShowCode(DEMO_QR))
                "code-nowifi" -> UiState(Screen.ShowCode(DEMO_QR), onWifi = false)
                "denied" -> UiState(Screen.Result(false, "Denied"))
                "failed" -> UiState(Screen.Result(false, "Not found. Same Wi-Fi? Vulti open?"))
                "failed-long" -> UiState(Screen.Result(false, "Mac not found. Same Wi-Fi? Vulti open?"))
                "failed-novault" -> UiState(Screen.Result(false, "No vault holiday on this phone"))
                "home" -> home
                "home-nowifi" -> home.copy(onWifi = false)
                "home-found" -> home.copy(screen = Screen.Home(found = Found("github", listOf(FoundLogin("github.com", "sam.rivera", "correct-horse-battery-staple")))))
                "home-found2" -> home.copy(screen = Screen.Home(found = Found("example", listOf(
                    FoundLogin("example.com", "sam.rivera@example.com", "Gz7!pQ2#vL9w"), FoundLogin("example.org", "work.account@example.com", "tide-lantern-41")))))
                "home-none" -> home.copy(screen = Screen.Home(notFound = "shop"))
                "home-saved" -> home.copy(screen = Screen.Home(note = "Saved. Joins the vault at next unlock."))
                "add-locked" -> home.copy(screen = Screen.AddLocked())
                "add-locked-prefilled" -> home.copy(screen = Screen.AddLocked("shop.example.com", "sam.rivera@example.com", "shop-pass-1"))
                "list" -> u.copy(pending = fakePending().take(1))
                "list-pending" -> u.copy(pending = fakePending())
                "list-clean" -> u
                "list-notlinked" -> u.copy(linkedTo = null)
                "list-neversynced" -> u.copy(linkedTo = null, syncedAtMs = 0)
                "list-empty" -> u.copy(entries = emptyList())
                "list-loading" -> u.copy(entries = emptyList(), ready = false, linkedTo = null, syncedAtMs = 0)
                "list-sort" -> u.copy(openDialog = "sort")
                "list-search" -> u.copy(query = "example")
                "list-nomatch" -> u.copy(query = "zzz")
                "detail" -> u.copy(screen = Screen.Detail("e1"))
                "detail-long" -> u.copy(screen = Screen.Detail("e6"))
                "detail-note" -> u.copy(screen = Screen.Detail("e10"))
                "detail-delete" -> u.copy(screen = Screen.Detail("e1"), openDialog = "delete")
                "detail-gone" -> u.copy(screen = Screen.Detail("missing"))
                "add" -> u.copy(screen = Screen.Edit(null))
                "edit" -> u.copy(screen = Screen.Edit("e6"))
                "save-from-browser" -> u.copy(screen = Screen.Edit(null, "shop.example.com", "sam.rivera@example.com", "shop-pass-1"))
                "pending" -> u.copy(screen = Screen.Pending, pending = fakePending())
                "pending-one" -> u.copy(screen = Screen.Pending, pending = fakePending().take(1))
                "settings" -> u.copy(screen = Screen.SettingsPage)
                "settings-notmain" -> u.copy(screen = Screen.SettingsPage, vaultName = "work", isMain = false)
                "delete-vault" -> u.copy(screen = Screen.SettingsPage, openDialog = "delete-vault")
                "fill-none" -> home
                else -> u
            }
        }
    }
}
