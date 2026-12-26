// Debug builds only (src/debug): every screen from made-up, in-memory data,
// to look at the UI without a vault or another device. It never creates the
// Controller, so it never reads or writes the store, the keys or the network.
//
//   adb shell am start -n org.vulti.app/com.vulti.app.DemoActivity --es demo list
//
// See android/README.md for the screen names. Buttons work within the demo
// (open a login, sort, add, lock, open a file, ...) on the made-up data only.
package com.vulti.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.pdf.PdfDocument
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
import com.vulti.app.ui.FilePreview
import com.vulti.app.ui.NO_PREVIEW
import com.vulti.app.ui.NoneFoundDialog
import com.vulti.app.ui.UiState
import com.vulti.app.ui.VultiApp
import com.vulti.engine.Kind
import com.vulti.engine.Preview
import com.vulti.engine.Sort
import com.vulti.engine.previewOf
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.Totp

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
        // "colour": the vault's (docs/APP-UI.md "Homes"), to see a screen as a second vault shows it.
        state = demoState(name).let { d -> intent?.getStringExtra("colour")?.let { c -> com.vulti.app.ui.FrontColour.name = c; d.copy(homes = d.homes.copy(colour = c)) } ?: d }
        // The screens a demo screen was opened from, for back.
        when (val s = state.screen) {
            is Screen.Preview -> { stack.addLast(Screen.VaultList); stack.addLast(Screen.Detail(s.id)) }
            is Screen.Detail, is Screen.Edit, is Screen.AddFile, Screen.Pending, Screen.SettingsPage -> stack.addLast(Screen.VaultList)
            Screen.SharingPage -> { stack.addLast(Screen.VaultList); stack.addLast(Screen.SettingsPage) }
            is Screen.SharingKind -> { stack.addLast(Screen.VaultList); stack.addLast(Screen.SettingsPage); stack.addLast(Screen.SharingPage) }
            is Screen.SharingMember -> { stack.addLast(Screen.VaultList); stack.addLast(Screen.SettingsPage); stack.addLast(Screen.SharingPage) }
            is Screen.BotAlways, is Screen.GrantLogins -> {
                stack.addLast(Screen.VaultList); stack.addLast(Screen.SettingsPage); stack.addLast(Screen.SharingPage)
                stack.addLast(Screen.SharingMember(DEMO_BOT.id))
            }
            is Screen.LoginAsk -> stack.addLast(if (s.locked) Screen.Home() else Screen.VaultList)
            is Screen.LockedLoginAsk -> stack.addLast(Screen.Home())
            is Screen.ShareCode, is Screen.ShareAsk -> { stack.addLast(Screen.VaultList); stack.addLast(Screen.SettingsPage) }
            is Screen.AddLocked, is Screen.AddItemLocked, is Screen.Inbox -> stack.addLast(Screen.Home())
            else -> {}
        }
    }

    private fun show(s: Screen) {
        // As in Controller: a preview lives only as long as its screen.
        if (s !is Screen.Preview) state.preview?.close()
        state = state.copy(screen = s, openDialog = null, preview = if (s is Screen.Preview) state.preview else null)
    }
    private fun push(s: Screen) { stack.addLast(state.screen); show(s) }

    private val actions = object : Actions {
        override fun back(): Boolean {
            when (val s = state.screen) {
                is Screen.Home -> if (s.found != null || s.notFound != null || s.note != null) show(Screen.Home()) else return false
                Screen.VaultList -> return false
                else -> show((stack.removeLastOrNull() ?: return false).let { if (it is Screen.Detail) it.copy(note = null) else it })
            }
            return true
        }
        override fun home() { stack.clear(); show(Screen.Home()) }
        override fun cancel() { back() }
        override fun startScan() = push(Screen.Scan)
        override fun startUnlock() = push(Screen.VaultName)
        // Whatever is typed leads to the code: the vault's name and any other name look the same.
        override fun unlock(name: String, error: (String) -> Unit) = show(Screen.ShowCode(DEMO_QR))
        override fun get(site: String, decoy: Boolean) {
            val q = site.trim().lowercase()
            val found = fakeEntries().filter { it.host == q || it.host.endsWith(".$q") }
            show(if (found.isEmpty()) Screen.Home(notFound = q) else Screen.Home(found = Found(q, found.map { FoundLogin(it.host, it.username, it.password) })))
        }
        override fun openInbox() = push(fakeInbox())
        override fun openAddLocked(site: String) { stack.clear(); stack.addLast(Screen.Home()); show(Screen.AddLocked(site)) }
        override fun openAddItemLocked(kind: String, preset: Map<String, String>) { stack.clear(); stack.addLast(Screen.Home()); show(Screen.AddItemLocked(kind, preset)) }
        override fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit,
                                    photos: List<com.vulti.app.ui.ScanPhoto>) {
            stack.clear(); show(Screen.Home(note = "Saved. Joins the vault at next unlock."))
        }
        override fun editLocked(login: FoundLogin) {
            stack.clear(); stack.addLast(Screen.Home())
            show(Screen.AddLocked(login.site, login.username, login.password, edit = true, totp = login.totp, notes = login.notes))
        }
        override fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?,
                                loginPage: String, error: (String) -> Unit) {
            if (!site.contains('.')) return error("Not a site")
            val from = state.sharedBy
            stack.clear(); show(Screen.Home(note = if (from != null) "Saved. Scan $from's code to send it." else "Saved. Joins the vault at next unlock."))
        }
        override fun openDetail(id: String) = push(Screen.Detail(id))
        override fun openSitePage(host: String) = push(Screen.Site(host))
        override fun openEdit(id: String?) = push(Screen.Edit(id))
        override fun openPending() = push(Screen.Pending)
        override fun openSettings() = push(Screen.SettingsPage)
        override fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                               loginPage: String, secondFactor: uniffi.vulti_ffi.SecondFactor?, label: String?, altSites: String?, error: (String) -> Unit) {
            if (!site.contains('.')) return error("Not a site")
            val now = System.currentTimeMillis().toULong() / 1000u
            val old = state.entries.firstOrNull { it.id == id }
            val e = old?.copy(host = site.trim(), username = username, password = password, notes = notes, quick = quick,
                label = label ?: old.label, updatedAt = now)
                ?: Entry("demo-${state.entries.size + 1}", site.trim(), username, password, notes, quick, now, now, false, label = label ?: "")
            state = state.copy(entries = state.entries.filter { it.id != e.id } + e)
            stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(e.id))
        }
        override fun pickFile() = push(Screen.AddFile(PICKED_NAME, PICKED_SIZE))
        override fun takePhoto() = push(Screen.AddFile("Photo 2026-11-28 140312.jpg", 1_843_200))
        override fun pickPhotos() = push(Screen.AddFile("Photo 2026-11-28 140312.jpg", 1_843_200))
        override fun saveFile(id: String?, label: String, notes: String, error: (String) -> Unit) {
            val now = System.currentTimeMillis().toULong() / 1000u
            val old = state.entries.firstOrNull { it.id == id }
            val e = old?.let { it.copy(notes = notes, file = it.file!!.copy(label = label.trim()), updatedAt = now) }
                ?: Entry("demo-${state.entries.size + 1}", "", "", "", notes, false, now, now, false,
                    FileRef(label.trim(), PICKED_NAME, "application/pdf", PICKED_SIZE.toULong(), blob(99), "demo"))
            state = state.copy(entries = state.entries.filter { it.id != e.id } + e, held = state.held + e.file!!.blob)
            stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(e.id))
        }
        override fun openFile(id: String) {
            val f = state.entries.firstOrNull { it.id == id }?.file ?: return
            val p = demoPreview(f)
            if (p == null) { show(Screen.Detail(id, NO_PREVIEW)); return }
            push(Screen.Preview(id))
            state = state.copy(preview = p)
        }
        override fun exportFile(id: String) {} // no system dialog in the demo
        override fun delete(id: String) { state = state.copy(entries = state.entries.filter { it.id != id }); stack.clear(); show(Screen.VaultList) }
        override fun resolve(p: PendingSave, r: SaveResolution) {
            state = state.copy(pending = state.pending.filter { it.record != p.record })
            if (state.pending.isEmpty()) { stack.clear(); show(Screen.VaultList) }
        }
        override fun lock() { stack.clear(); state = demoState("home") }
        override fun setQuery(q: String) { state = state.copy(query = q) }
        override fun setSort(s: Sort) { state = state.copy(sort = s) }
        override fun setKind(k: Kind) { state = state.copy(kind = k) }
        override fun setDecoyOnly(on: Boolean) { state = state.copy(decoyOnly = on, sharedOnly = if (on) false else state.sharedOnly) }
        override fun setSharedOnly(on: Boolean) { state = state.copy(sharedOnly = on, decoyOnly = if (on) false else state.decoyOnly) }
        override fun setShared(id: String, on: Boolean) {
            val old = state.sharing.state ?: demoShared()
            state = sharing(state, old.copy(ids = if (on) (old.ids + id).distinct() else old.ids - id)).copy(openDialog = null)
        }
        override fun setShareKind(kind: String, on: Boolean) {
            val old = state.sharing.state ?: demoShared()
            state = sharing(state, if (kind == "login") old.copy(all = on) else old.copy(kinds = if (on) (old.kinds + kind).distinct() else old.kinds - kind))
        }
        override fun setShareEverything(on: Boolean) {
            val old = state.sharing.state ?: demoShared()
            state = sharing(state, old.copy(all = on, kinds = if (on) com.vulti.engine.Sharing.WHOLE else emptyList()))
        }
        override fun openSharing() = push(Screen.SharingPage)
        override fun openSharingKind(kind: String) = push(Screen.SharingKind(kind))
        override fun removeMember(id: String) { state = state.copy(members = state.members.filter { it.id != id }, openDialog = null) }
        override fun openSharingMember(member: String) = push(Screen.SharingMember(member))
        override fun setAskFirst(member: String, on: Boolean) {
            state = state.copy(members = state.members.map { if (it.id == member) it.copy(ask = on) else it })
        }
        override fun openBotAlways(member: String) = push(Screen.BotAlways(member))
        override fun setAlwaysAvailable(member: String, id: String, on: Boolean) {
            state = state.copy(members = state.members.map { if (it.id == member) it.copy(openIds = if (on) it.openIds + id else it.openIds - id) else it })
        }
        override fun openGrant(member: String, grant: String) = push(Screen.GrantLogins(member, grant))
        override fun endLoginAccess(grant: String) { state = state.copy(loginGrants = state.loginGrants.filter { it.id != grant }) }
        override fun allowLoginAsk(ids: Set<String>, minutes: Int) {
            val s = state.screen as? Screen.LoginAsk ?: return
            if (ids.isEmpty()) declineLoginAsk() else { stack.clear(); show(if (s.locked) Screen.Home() else Screen.VaultList) }
        }
        override fun declineLoginAsk() { val s = state.screen; stack.clear(); show(if ((s as? Screen.LoginAsk)?.locked == true) Screen.Home() else Screen.VaultList) }
        override fun closeLoginAsk() { val s = state.screen; stack.clear(); show(if (s is Screen.LockedLoginAsk) Screen.Home() else Screen.VaultList) }
        override fun reviewLoginAsk() { show(Screen.LoginAsk(demoLoginAsk(change = false), locked = true, needUnlock = 1)) }
        override fun startShare() = push(Screen.ShareCode(DEMO_SHARE_QR))
        override fun answerShare(share: Boolean) {
            stack.clear(); stack.addLast(Screen.VaultList)
            show(if (share) Screen.Result(true, "Shared with Pat's Pixel") else Screen.SettingsPage)
        }
        override fun leave() { stack.clear(); state = demoState("home-novault") }
        override fun setInDecoy(id: String, on: Boolean) {
            state = state.copy(decoyIds = if (on) state.decoyIds + id else state.decoyIds - id, openDialog = null)
        }
        override fun setDecoyRetired(on: Boolean) { state = state.copy(decoyRetired = on) }
        override fun setRemindUnsynced(on: Boolean) { state = state.copy(remindUnsynced = on) }
        override fun deleteVault() { stack.clear(); state = demoState(if (state.hasMain) "home-novault" else "home") }
        override fun copy(text: String, secret: Boolean) {}
    }

    companion object {
        /** Looks like a real code; unlocks nothing. */
        private const val DEMO_QR = "VULTI1:demo-not-a-real-code-0123456789abcdef0123456789abcdef0123456789abcdef"
        /** A share QR carries no vault name; this one reaches nothing either. */
        private const val DEMO_SHARE_QR = "demo-not-a-real-share-offer-0123456789abcdef0123456789abcdef"

        /** The logins shared in the demo: one also in the decoy. */
        private val DEMO_SHARED = setOf("e3", "e5", "e12")
        private fun demoShared(ids: Set<String> = DEMO_SHARED, all: Boolean = false) =
            uniffi.vulti_ffi.SharedState(all, ids.toList(), emptyList(), 0u, 0u)
        /** [u] with what [shared] shares of its entries, as the core works it out. */
        private fun sharing(u: UiState, shared: uniffi.vulti_ffi.SharedState): UiState =
            com.vulti.engine.Sharing.view(shared, u.entries).let { u.copy(sharing = it, sharedIds = it.shared) }

        fun fakeMembers(): List<SharedMember> = listOf(
            // Up to date, 2 hours ago; an older set, 3 days ago; added but never connected.
            SharedMember("m1", "Pat's Pixel", "phone", ByteArray(65), ByteArray(65), 0u, at(30),
                lastSeen = (System.currentTimeMillis() / 1000 - 2 * 3600).toULong(), synced = DEMO_DIGEST),
            SharedMember("m2", "Alex", "mac", ByteArray(65), ByteArray(0), 502u, at(10), lastSeen = at(3), synced = "0".repeat(64)),
            SharedMember("m3", "Jo's phone", "phone", ByteArray(65), ByteArray(65), 0u, at(1)),
        )

        /** A bot on Ask first (SPEC.md 6.33): electric.example.net is always available. */
        private val DEMO_BOT = SharedMember("b1", "Grok bot", "phone", ByteArray(65), ByteArray(65), 0u, at(2),
            lastSeen = (System.currentTimeMillis() / 1000 - 600).toULong(), synced = "d".repeat(64), agent = true, ask = true, openIds = listOf("e9"))

        /** [u] with the bot among its members, on [screen]: it gets four logins, and two are allowed for the next hour. */
        private fun bot(u: UiState, screen: Screen): UiState {
            val gets = listOf("e1", "e3", "e5", "e9").map { id -> u.entries.first { it.id == id }.let { com.vulti.engine.BotLogin(it.id, it.host, it.username) } }
            val grant = com.vulti.engine.RunningGrant("g1", DEMO_BOT.id, DEMO_BOT.name, listOf("e3", "e5"), System.currentTimeMillis() / 1000 + 3600, "use")
            return u.copy(screen = screen, members = u.members + DEMO_BOT, memberSharing = u.sharing, botLogins = gets, loginGrants = listOf(grant))
        }

        /** The bot asks for two logins, to use them or ([change]) to change their passwords. */
        private fun demoLoginAsk(change: Boolean): com.vulti.engine.LoginAsk {
            val health = listOf(
                uniffi.vulti_ffi.AskHealth(listOf("reused"), 2u, 1u, "", 0u),
                uniffi.vulti_ffi.AskHealth(listOf("weak", "old"), 0u, 0u, "Too short", at(800)),
            )
            val logins = listOf("e4", "e11").mapIndexed { i, id ->
                fakeEntries().first { it.id == id }.let { uniffi.vulti_ffi.AskFirstLogin(it.id, it.host, it.username, false, if (change) health[i] else null) }
            }
            return com.vulti.engine.LoginAsk("ask1", DEMO_BOT.id, DEMO_BOT.name, "", if (change) "change" else "use",
                if (change) "change the weak and reused passwords" else "pay the electricity bill", logins, System.currentTimeMillis())
        }

        /** The same ask on a locked phone, before its user check. */
        private fun demoLockedAsk() = com.vulti.engine.LockedLoginAsk("ask1", DEMO_BOT.id, listOf("e4", "e11"), "use", "pay the electricity bill", System.currentTimeMillis())

        /** The demo's "what is shared now": Pat's Pixel holds it. */
        private val DEMO_DIGEST = "d".repeat(64)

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

        private const val PICKED_NAME = "Insurance policy 2026.pdf"
        private const val PICKED_SIZE = 482_133L

        /** A made-up blob id: 64 hex characters. */
        private fun blob(n: Int) = "%064x".format(n)

        private fun file(id: String, label: String, name: String, mime: String, size: Long, n: Int, notes: String, days: Int) =
            Entry(id, "", "", "", notes, false, at(days), at(days), false, FileRef(label, name, mime, size.toULong(), blob(n), "demo"))

        fun fakeFiles(): List<Entry> = listOf(
            file("f1", "Passport", "passport-scan.pdf", "application/pdf", 1_234_567, 1, "Expires June 2031.", 210),
            file("f2", "Lease", "lease-2026.txt", "text/plain", 18_204, 2, "", 95),
            file("f3", "House photo", "front-door.jpg", "image/jpeg", 3_402_118, 3, "", 20),
            file("f4", "Tax return", "tax-return-2025.xlsx", "", 88_431, 4, "", 14),
            file("f5", "Recovery key", "RECOVERY", "", 512, 5, "Printed copy in the safe.", 2),
        )

        /** Blobs on this device in the demo: all but the photo, which is "Not on this device yet". */
        private val heldFiles = setOf(blob(1), blob(2), blob(4), blob(5))

        /** What Open shows for a made-up file: drawn here, then through the app's own preview code. */
        fun demoPreview(f: FileRef): FilePreview? = when (previewOf(f)) {
            Preview.IMAGE -> {
                val b = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
                Canvas(b).drawRect(0f, 0f, 1200f, 900f, Paint().apply {
                    shader = LinearGradient(0f, 0f, 1200f, 900f, 0xFF3F6FD8.toInt(), 0xFFF2B36B.toInt(), Shader.TileMode.CLAMP)
                })
                val out = java.io.ByteArrayOutputStream()
                b.compress(Bitmap.CompressFormat.PNG, 100, out)
                buildPreview(f, out.toByteArray())
            }
            Preview.TEXT -> buildPreview(f, ("RESIDENTIAL LEASE (made up for the demo)\n\n" +
                (1..40).joinToString("\n") { "$it. The tenant and the landlord agree to clause $it." }).toByteArray())
            Preview.PDF -> {
                val doc = PdfDocument()
                val paint = Paint().apply { textSize = 18f }
                for (i in 1..3) {
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, i).create())
                    page.canvas.drawText("Passport scan (made up), page $i of 3", 60f, 100f, paint)
                    page.canvas.drawRect(60f, 140f, 535f, 400f, Paint().apply { color = 0xFFDDE3EA.toInt() })
                    doc.finishPage(page)
                }
                val out = java.io.ByteArrayOutputStream()
                doc.writeTo(out); doc.close()
                buildPreview(f, out.toByteArray())
            }
            Preview.NONE -> null
        }

        fun fakePending(): List<PendingSave> = listOf(
            PendingSave("p1", "github.com", "sam.rivera", "new-github-pass", notes = "", savedAt = at(1), matches = listOf("e1"), editOf = null, secondFactor = null, keepsPassword = false),
            PendingSave("p2", "shop.example.com", "sam.rivera@example.com", "shop-pass-1", notes = "", savedAt = at(1), matches = emptyList(), editOf = null, secondFactor = null, keepsPassword = false),
        )

        fun unlocked(): UiState = UiState(
            screen = Screen.VaultList, entries = fakeEntries(), pending = emptyList(),
            linkedTo = "Sam's MacBook Air", syncedAtMs = System.currentTimeMillis() - 4 * 60_000,
            hasMain = true, vaultName = "main", keyStorage = "StrongBox",
            decoyIds = setOf("e4", "e12"),
            members = fakeMembers(), memberDigests = fakeMembers().associate { it.id to DEMO_DIGEST },
        ).let { sharing(it, demoShared()) }

        fun demoState(name: String): UiState {
            val u = unlocked()
            val files = u.copy(entries = fakeEntries() + fakeFiles(), held = heldFiles)
            fun previewScreen(id: String) = files.copy(screen = Screen.Preview(id), preview = demoPreview(fakeFiles().first { it.id == id }.file!!))
            val home = UiState(Screen.Home(), hasMain = true)
            return when (name) {
                // Canonical names shared with desktop ScreenshotTest and Apple shots (flows/screens.py).
                "locked-home" -> home
                "vault-list" -> u
                "login-detail" -> u.copy(screen = Screen.Detail("e1"))
                "home-novault" -> UiState(Screen.Home())
                "home-novault-nowifi" -> UiState(Screen.Home(), onWifi = false)
                "name" -> UiState(Screen.VaultName)
                "no-vault" -> UiState(Screen.NoVault("demo"))
                "no-vault-nowifi" -> UiState(Screen.NoVault("demo"), onWifi = false)
                "scan" -> UiState(Screen.Scan)
                "scan-nowifi" -> UiState(Screen.Scan, onWifi = false)
                "finding" -> UiState(Screen.Busy("Finding Mac"))
                "finding-phone" -> UiState(Screen.Busy("Finding Sam's MacBook Air"))
                "paired" -> UiState(Screen.Busy("Paired", "Now scan the Mac with your other phone", done = true))
                "creating" -> UiState(Screen.Busy("Creating vault"))
                "renaming" -> UiState(Screen.Busy("Renaming vault", "New name: holiday"))
                "renamed" -> UiState(Screen.Result(true, "Renamed", "Unlock with holiday from now on"))
                "adding" -> UiState(Screen.Busy("Adding a phone", "Now scan the Mac with the new phone"))
                "adding-new" -> UiState(Screen.Busy("Adding this phone"))
                "added" -> UiState(Screen.Result(true, "Phone added", "Your lost phone can no longer unlock the vault"))
                "added-new" -> UiState(Screen.Result(true, "Phone added", "Unlock with your Mac to bring your passwords over"))
                "failed-add" -> UiState(Screen.Result(false, "Could not add the device"))
                "unlocking" -> UiState(Screen.Busy("Unlocking with Sam's MacBook Air"))
                "busy" -> UiState(Screen.Busy())
                "busy-nowifi" -> UiState(Screen.Busy("Finding Mac"), onWifi = false)
                "code" -> UiState(Screen.ShowCode(DEMO_QR))
                "code-nowifi" -> UiState(Screen.ShowCode(DEMO_QR), onWifi = false)
                "denied" -> UiState(Screen.Result(false, "Denied"))
                "failed" -> UiState(Screen.Result(false, "Not found. Same Wi-Fi? Vulti open?"))
                "failed-long" -> UiState(Screen.Result(false, "Mac not found. Same Wi-Fi? Vulti open?"))
                "failed-setup" -> UiState(Screen.Result(false, "Already set up"))
                "home" -> home
                "home-nowifi" -> home.copy(onWifi = false)
                "home-found" -> home.copy(screen = Screen.Home(found = Found("github", listOf(FoundLogin("github.com", "sam.rivera", "correct-horse-battery-staple")))))
                "home-found2" -> home.copy(screen = Screen.Home(found = Found("example", listOf(
                    FoundLogin("example.com", "sam.rivera@example.com", "Gz7!pQ2#vL9w"), FoundLogin("example.org", "work.account@example.com", "tide-lantern-41")))))
                "home-none" -> home.copy(screen = Screen.Home(notFound = "shop"))
                "home-unsynced" -> home.copy(unsynced = 3)
                "unsynced", "inbox" -> home.copy(unsynced = 3, news = 2, sharedBy = "Sam's Pixel", screen = fakeInbox(),
                    connections = listOf(com.vulti.engine.Connections.Peer("Sam's iPhone", "Wi-Fi"), com.vulti.engine.Connections.Peer("Sam's Mac", "tailcat")),
                    syncedAtMs = System.currentTimeMillis() - 4 * 60_000)
                "inbox-empty" -> home.copy(screen = Screen.Inbox(com.vulti.engine.NewsList(emptyList(), emptyList(), 0), com.vulti.engine.UnsyncedList(emptyList(), 0), true))
                "home-saved" -> home.copy(screen = Screen.Home(note = "Saved. Joins the vault at next unlock."))
                "add-locked" -> home.copy(screen = Screen.AddLocked())
                "add-locked-card" -> home.copy(screen = Screen.AddItemLocked("card"))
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
                "list-decoy" -> u.copy(decoyOnly = true)
                "list-decoy-search" -> u.copy(decoyOnly = true, query = "zoom")
                "list-decoy-none" -> u.copy(decoyOnly = true, decoyIds = emptySet())
                "list-row-menu" -> u.copy(openDialog = "row")
                "detail-decoy" -> u.copy(screen = Screen.Detail("e4"))
                "settings" -> u.copy(screen = Screen.SettingsPage)
                "settings-notmain" -> u.copy(screen = Screen.SettingsPage, vaultName = "work")
                "delete-vault" -> u.copy(screen = Screen.SettingsPage, openDialog = "delete-vault")
                "fill-none" -> home
                "setup-watch" -> UiState(Screen.AddVault, watchSetup = true)
                "watch-add-choice" -> u.copy(screen = Screen.AddDeviceChoice)
                "watch-add" -> UiState(Screen.AddWatch())
                "watch-spare" -> UiState(Screen.SpareKey)
                "watch-silent" -> UiState(Screen.NeedCode("Your watch didn't answer", "Open Vulti on your watch and hold it near, or scan your code", "demo"))
                "watch-code" -> UiState(Screen.NeedCode("Scan your code", "Adding your watch needs it"))
                "watch-remove-form" -> u.copy(screen = Screen.RemoveWatch(6, "Pixel Watch"), twoDevices = true)
                "watch-settings" -> u.copy(screen = Screen.SettingsPage, canAddWatch = true, watches = listOf(
                    WatchRow(6, "Pixel Watch", "Helped 2 minutes ago", leftOut = false, dead = false),
                    WatchRow(7, "Galaxy Watch", "Left out by a key change", leftOut = true, dead = true)))
                "watch-remove" -> u.copy(screen = Screen.SettingsPage, openDialog = "remove-watch", watches = listOf(
                    WatchRow(6, "Pixel Watch", "Not used yet", leftOut = false, dead = false)))
                "list-files" -> files
                "list-filter" -> files.copy(openDialog = "filter")
                "list-only-files" -> files.copy(kind = Kind.FILES)
                "list-search-file" -> files.copy(query = "pass")
                "add-menu" -> files.copy(openDialog = "add")
                "list-empty-menu" -> u.copy(entries = emptyList(), openDialog = "add")
                "add-file" -> files.copy(screen = Screen.AddFile(PICKED_NAME, PICKED_SIZE))
                "add-file-toolarge" -> files.copy(screen = Screen.AddFile("Holiday video.mov", 48_211_945, tooLarge = true))
                "file" -> files.copy(screen = Screen.Detail("f1"))
                "file-missing" -> files.copy(screen = Screen.Detail("f3"))
                "file-nopreview" -> files.copy(screen = Screen.Detail("f4", NO_PREVIEW))
                "file-delete" -> files.copy(screen = Screen.Detail("f1"), openDialog = "delete")
                "edit-file" -> files.copy(screen = Screen.Edit("f1"))
                "preview-image" -> previewScreen("f3").copy(held = heldFiles + blob(3))
                "preview-text" -> previewScreen("f2")
                "preview-pdf" -> previewScreen("f1")
                // Sharing (APP-UI.md "Sharing"). The owner:
                "list-shared" -> u.copy(sharedOnly = true)
                "list-shared-none" -> sharing(u, demoShared(emptySet())).copy(sharedOnly = true)
                "list-shared-nobody" -> u.copy(sharedOnly = true, members = emptyList())
                "list-shared-all" -> sharing(u, demoShared(all = true)).copy(sharedOnly = true)
                "detail-shared" -> u.copy(screen = Screen.Detail("e12"))
                "detail-shared-all" -> sharing(u, demoShared(all = true)).copy(screen = Screen.Detail("e1"))
                "settings-sharing" -> u.copy(screen = Screen.SharingPage)
                "settings-sharing-none" -> sharing(u, demoShared(emptySet())).copy(screen = Screen.SharingPage, members = emptyList())
                "settings-sharing-kind" -> u.copy(screen = Screen.SharingKind("login"))
                "settings-remove-member" -> u.copy(screen = Screen.SharingMember(u.members.first().id), openDialog = "remove-member")
                // Ask first (SPEC.md 6.33): a bot's page, its Always available list, and its asks for logins.
                "settings-bot" -> bot(u, Screen.SharingMember(DEMO_BOT.id))
                "settings-bot-always" -> bot(u, Screen.BotAlways(DEMO_BOT.id))
                "settings-bot-grant" -> bot(u, Screen.GrantLogins(DEMO_BOT.id, "g1"))
                "login-ask" -> bot(u, Screen.LoginAsk(demoLoginAsk(change = false)))
                "login-ask-locked" -> home.copy(screen = Screen.LockedLoginAsk(demoLockedAsk()))
                "login-ask-reviewed" -> home.copy(screen = Screen.LoginAsk(demoLoginAsk(change = false), locked = true, needUnlock = 1))
                "login-ask-change" -> bot(u, Screen.LoginAsk(demoLoginAsk(change = true)))
                "share-code" -> u.copy(screen = Screen.ShareCode(DEMO_SHARE_QR))
                "share-code-nowifi" -> u.copy(screen = Screen.ShareCode(DEMO_SHARE_QR), onWifi = false)
                "share-ask" -> u.copy(screen = Screen.ShareAsk("Pat's Pixel"))
                "shared-with" -> u.copy(screen = Screen.Result(true, "Shared with Pat's Pixel"))
                // The other person's phone:
                "share-finding" -> UiState(Screen.Busy("Finding Sam's Pixel"))
                "shared-by" -> UiState(Screen.Result(true, "Shared by Sam's Pixel"))
                "shared-updated" -> UiState(Screen.Result(true, "Updated"))
                "share-own-vault" -> home.copy(screen = Screen.Result(false, "This phone has its own vault"))
                "share-denied" -> UiState(Screen.Result(false, "Not shared"))
                "share-removed" -> UiState(Screen.Result(false, "No longer shared"))
                "home-member" -> home.copy(sharedBy = "Sam's Pixel")
                // Automatic sync brought the owner's logins (or nothing new) at 9:41 today.
                "home-member-updated" -> home.copy(sharedBy = "Sam's Pixel", sharedUpdatedMs = System.currentTimeMillis() - 20 * 60_000)
                "home-member-saved" -> home.copy(screen = Screen.Home(note = "Saved. Scan Sam's Pixel's code to send it."), sharedBy = "Sam's Pixel")
                "home-member-leave" -> home.copy(sharedBy = "Sam's Pixel", openDialog = "leave")
                else -> u
            }
        }
    }
}

/** Unsynced changes for the demo: this phone's own and one for the owner of the shared logins. */
private fun fakeInbox(): Screen.Inbox {
    val now = System.currentTimeMillis()
    return Screen.Inbox(com.vulti.engine.NewsList(listOf(
        com.vulti.engine.UnsyncedChange("mail.example.com", "sam.rivera@example.com", "edit", now - 40 * 60_000, false),
        com.vulti.engine.UnsyncedChange("travel.example", "sam", "add", now - 2 * 3_600_000, false),
    ), listOf(com.vulti.engine.UnsyncedChange("news.example", "sam.rivera", "used", now - 20 * 60_000, false)), 0), fakeUnsynced(), true)
}

private fun fakeUnsynced(): com.vulti.engine.UnsyncedList {
    val now = System.currentTimeMillis()
    return com.vulti.engine.UnsyncedList(listOf(
        com.vulti.engine.UnsyncedChange("shop.example.com", "sam.rivera@example.com", "add", now - 5 * 60_000, false),
        com.vulti.engine.UnsyncedChange("github.com", "sam.rivera", "edit", now - 3 * 3_600_000, false),
        com.vulti.engine.UnsyncedChange("bank.example", "sam", "passkey", now - 26 * 3_600_000, true),
    ), 0)
}
