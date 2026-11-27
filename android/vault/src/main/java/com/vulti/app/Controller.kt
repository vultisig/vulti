// App-scoped state machine between the screens and the engine (APP-UI.md).
// Lives in the process, not the activity, so it survives activity
// recreation. All state changes happen on the main thread; network and
// crypto run on worker threads.
package com.vulti.app

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.vulti.engine.Engine
import com.vulti.engine.EngineListener
import com.vulti.engine.Link
import com.vulti.engine.LinkListener
import com.vulti.engine.NotApprovedException
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.Sort
import com.vulti.engine.Stage
import com.vulti.engine.VaultSession
import com.vulti.engine.siteToHost
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.VaultContents
import java.util.concurrent.Executors

private const val TAG = "Vulti"

sealed class Screen {
    /** No vault: "Scan". */
    object NoVault : Screen()
    object Scan : Screen()
    /** Working. `title` and `hint` say what is happening or what to do next. */
    data class Busy(val title: String? = null, val hint: String? = null, val done: Boolean = false) : Screen()
    /** Guest: "Unlock with <name>?" */
    data class Ask(val name: String) : Screen()
    /** Host: the unlock QR. */
    data class ShowCode(val qr: String) : Screen()
    /** Denied or failed: a cross with one line, and "Done". */
    data class Result(val ok: Boolean, val line: String) : Screen()
    /** Locked home: Get + Add + Unlock. */
    data class Home(val found: Found? = null, val notFound: String? = null, val note: String? = null) : Screen()
    data class AddLocked(val site: String = "", val username: String = "", val password: String = "") : Screen()
    // Unlocked
    object VaultList : Screen()
    data class Detail(val id: String) : Screen()
    /** id == null: "+" (new entry), with optional prefill. */
    data class Edit(val id: String?, val site: String = "", val username: String = "", val password: String = "") : Screen()
    object Pending : Screen()
    object SettingsPage : Screen()
}

data class Found(val site: String, val credentials: List<Credential>)

/** What the activity provides: biometrics, and a way to close itself. */
interface Ui {
    /** BiometricPrompt (strong biometric or device credential). done(true) only on success. */
    fun authenticate(title: String, done: (Boolean) -> Unit)
}

class Controller private constructor(context: Context) {
    val app: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor() // protocol runs (block for a long time)
    private val io = Executors.newSingleThreadExecutor()     // vault edits, quick store, files
    val store = FileStore(app)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Approval lasts a little less than the key's own window, so the app never asks the key outside it. */
    val quick = QuickTier(store, QuickKey, (QuickKey.WINDOW_S - 1) * 1000L)

    @Volatile private var engine: Engine? = null
    @Volatile private var hasVaultCache: Boolean? = null

    var vault: VaultSession? = null
        private set
    var link: Link? = null
        private set

    var screen: Screen = Screen.NoVault
        private set
    private val stack = ArrayDeque<Screen>()

    var ui: Ui? = null
    /** full = the screen changed; otherwise only data on it (list, link status). */
    var onChange: ((full: Boolean) -> Unit)? = null

    // List state kept across navigation.
    var query = ""
    var sort = Sort.NAME

    init {
        screen = base()
        prepareQuickKey()
    }

    /** Create the quick key ahead of the first approval (StrongBox key generation is slow). */
    private fun prepareQuickKey() = io.execute {
        if (hasVault()) try { QuickKey.ensure() } catch (e: Exception) { Log.w(TAG, "quick key: ${e::class.java.simpleName}") }
    }

    val deviceName: String by lazy {
        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    // ------------------------------------------------------------ navigation

    private fun onMain(body: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) body() else main.post(body)
    }

    private fun show(s: Screen) = onMain {
        screen = s
        onChange?.invoke(true)
    }

    private fun data() = onMain { onChange?.invoke(false) }

    fun hasVault(): Boolean = hasVaultCache ?: (try { store.load() != null } catch (e: Exception) { false }).also { hasVaultCache = it }

    val isUnlocked get() = vault != null

    private fun base(): Screen = when {
        vault != null -> Screen.VaultList
        hasVault() -> Screen.Home()
        else -> Screen.NoVault
    }

    /** Back to the base screen of the current state. */
    fun home() { stack.clear(); show(base()) }

    private fun push(s: Screen) { stack.addLast(screen); show(s) }

    /** System back. Returns false when the activity should close. */
    fun back(): Boolean {
        when (val s = screen) {
            Screen.NoVault, Screen.VaultList -> return false
            is Screen.Home -> if (s.found != null || s.notFound != null || s.note != null) show(Screen.Home()) else return false
            Screen.Scan, is Screen.Busy, is Screen.ShowCode -> cancel()
            is Screen.Ask -> engine?.decide(false)
            is Screen.Result -> home()
            else -> {
                val prev = stack.removeLastOrNull()
                if (prev == null || (prev is Screen.Detail && vault?.entry(prev.id) == null)) home() else show(prev)
            }
        }
        return true
    }

    // ---------------------------------------------------------- scan / setup

    fun startScan() = push(Screen.Scan)

    private val listener = object : EngineListener {
        override fun onStage(stage: Stage) = show(when (stage) {
            Stage.WAITING_FOR_OTHER_PHONE -> Screen.Busy("Paired", "Now scan the Mac with your other phone", done = true)
            Stage.CREATING_VAULT -> Screen.Busy("Creating vault")
        })
        override fun onFinding(device: String) = show(Screen.Busy("Finding $device"))
        override fun onAsk(peerName: String) = show(Screen.Ask(peerName))
        override fun onQr(qr: String) = show(Screen.ShowCode(qr))
        override fun onGuestConnected() = show(Screen.Busy(null, "Confirm on the other device"))
    }

    private fun newEngine() = Engine(KeystoreIdentity.getOrCreate(), store, NsdHubFinder(app), NsdAdvertiser(app), deviceName, listener)

    fun scanned(qr: String) {
        val setup = !hasVault()
        show(Screen.Busy(if (setup) "Finding Mac" else null))
        run(setup) { e -> if (setup) e.setup(qr) else e.join(qr) }
    }

    @Volatile private var running = false
    @Volatile private var cancelRequested = false
    /** Set by VultiApp: some Vulti activity is started. */
    @Volatile var foreground = false

    private fun run(setup: Boolean, body: (Engine) -> Outcome) {
        running = true
        cancelRequested = false
        worker.execute {
            val outcome = try {
                val e = newEngine()
                engine = e
                if (cancelRequested) Outcome.Cancelled else body(e)
            } catch (t: Throwable) {
                Log.e(TAG, "engine", t)
                Outcome.Failed(t.message ?: t::class.java.simpleName)
            } finally {
                engine = null
                running = false
                hasVaultCache = null
            }
            Log.i(TAG, "outcome: $outcome")
            onMain {
                when (outcome) {
                    is Outcome.SetupDone -> { prepareQuickKey(); home() }
                    is Outcome.Unlocked -> {
                        adopt(outcome)
                        if (!foreground) lock() // finished after the app went to the background
                    }
                    is Outcome.Denied -> show(Screen.Result(false, "Denied"))
                    is Outcome.Cancelled -> home()
                    is Outcome.Failed -> show(Screen.Result(false, failureLine(outcome.reason, setup)))
                }
            }
        }
    }

    var onWifi: () -> Boolean = { true }

    fun failureLine(reason: String, setup: Boolean): String = when (reason) {
        "no hub found" -> if (!onWifi()) NO_WIFI else if (setup) "Mac not found. Same Wi-Fi? Vulti open?" else "Not found. Same Wi-Fi? Vulti open?"
        "unknown device" -> "Not one of this vault's devices"
        "challenge does not match this vault" -> "A different vault"
        "hub did not answer" -> "No answer"
        "connection closed" -> "Connection lost"
        "not a Vulti code", "not an unlock code", "wrong code type" -> "Not a Vulti unlock code"
        else -> reason.replaceFirstChar { it.uppercase() }
    }

    fun cancel() {
        val e = engine
        when {
            e != null -> e.cancel()
            running -> cancelRequested = true // the engine is still being created
            else -> home()
        }
    }

    /** "Unlock with <name>?": approve only after biometrics succeed. */
    fun approve(name: String) {
        val u = ui ?: return
        u.authenticate("Unlock with $name?") { ok ->
            if (ok) {
                quick.approved()
                show(Screen.Busy())
                engine?.decide(true)
            }
        }
    }

    fun deny() { engine?.decide(false) }

    /** Phone host: biometrics first, then the QR. */
    fun showCode() {
        val u = ui ?: return
        u.authenticate("Unlock") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            show(Screen.Busy())
            run(false) { it.host() }
        }
    }

    // ---------------------------------------------------------- unlocked

    private fun adopt(u: Outcome.Unlocked) {
        vault = u.vault
        link = u.link
        u.vault.listeners.add(object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) {
                if (vault !== u.vault) return
                refreshQuick(contents)
                data()
            }
        })
        u.link.listeners.add(object : LinkListener {
            override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) = data()
        })
        u.link.start()
        // If no initial delta arrives (link dropped at once), show the list anyway.
        main.postDelayed({ io.execute { if (vault === u.vault) u.vault.ensureReady() } }, 5_000)
        touch()
        stack.clear()
        show(Screen.VaultList)
    }

    private fun refreshQuick(contents: VaultContents) {
        val v = vault ?: return
        if (!v.ready) return
        quick.noteEntries(contents.entries)
        io.execute {
            try { quick.rebuildIfApproved() } catch (e: Exception) { Log.w(TAG, "quick rebuild: ${e::class.java.simpleName}") }
        }
    }

    fun openDetail(id: String) = push(Screen.Detail(id))
    fun openEdit(id: String?) = push(Screen.Edit(id))
    fun openPending() = push(Screen.Pending)
    fun openSettings() = push(Screen.SettingsPage)

    /** Save from the entry form ("+" or Edit). */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quickAccess: Boolean, error: (String) -> Unit) {
        val v = vault ?: return
        val host = siteToHost(site) ?: return error("Not a site")
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val saved = if (old != null) v.edit(old, host, username, password, notes, quickAccess)
                else v.add(host, username, password, notes, quickAccess)
                onMain { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) }
            } catch (e: Exception) {
                onMain { error(e.message ?: "Not saved") }
            }
        }
    }

    fun delete(id: String) {
        val v = vault ?: return
        io.execute {
            v.entry(id)?.let { v.delete(it) }
            onMain { home() }
        }
    }

    fun resolve(p: PendingSave, r: SaveResolution) {
        val v = vault ?: return
        io.execute {
            try { v.resolve(p, r) } catch (e: Exception) { Log.w(TAG, "resolve: ${e::class.java.simpleName}") }
            onMain { if ((vault?.contents?.pending ?: emptyList()).isEmpty()) home() else data() }
        }
    }

    /** Lock button. If the quick store missed changes, one prompt brings it up to date first. */
    fun lockPressed() {
        val u = ui
        if (vault != null && quick.isDirty && u != null) {
            u.authenticate("Update quick access") { ok ->
                if (!ok) { lock(); return@authenticate }
                quick.approved()
                io.execute {
                    try { quick.rebuildIfApproved() } catch (_: Exception) {}
                    onMain { lock() }
                }
            }
        } else lock()
    }

    fun lock() {
        engine?.cancel()
        link?.bye()
        vault?.lock()
        quick.locked()
        vault = null
        link = null
        main.removeCallbacks(autoLock)
        home()
    }

    // ------------------------------------------------------------- auto-lock

    var autoLockMinutes: Int
        get() = prefs.getInt("auto_lock", 5)
        set(v) { prefs.edit().putInt("auto_lock", v).apply(); touch() }

    private val autoLock = Runnable { if (vault != null) lock() }

    /** Any user interaction restarts the idle timer. */
    fun touch() {
        main.removeCallbacks(autoLock)
        if (vault != null) main.postDelayed(autoLock, autoLockMinutes * 60_000L)
    }

    /** The app went to the background: phones lock, unlock attempts stop, Get results clear. */
    fun onBackground() {
        if (vault != null) { lock(); return }
        when (screen) {
            Screen.Scan, is Screen.Ask, is Screen.ShowCode -> cancel()
            is Screen.Busy -> if (hasVault()) cancel() // setup keeps running: the Mac waits for the other phone
            is Screen.Home -> show(Screen.Home())
            else -> {}
        }
    }

    // ------------------------------------------------------------ locked home

    fun get(site: String) {
        val host = siteToHost(site)
        if (host == null) { show(Screen.Home(notFound = site.trim())); return }
        val u = ui ?: return
        u.authenticate("Get $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                val result = try {
                    quick.lookup(host)
                } catch (e: NotApprovedException) {
                    null
                } catch (e: Exception) {
                    Log.w(TAG, "get: ${e::class.java.simpleName}")
                    null
                }
                onMain {
                    if (result == null) show(Screen.Result(false, "Not approved"))
                    else if (result.isEmpty()) show(Screen.Home(notFound = host))
                    else show(Screen.Home(found = Found(host, result)))
                }
            }
        }
    }

    fun openAddLocked(site: String = "", username: String = "", password: String = "") {
        stack.clear()
        stack.addLast(Screen.Home())
        show(Screen.AddLocked(site, username, password))
    }

    /** Locked Add: a proposal in the vault log plus this device's quick store. One approval. */
    fun saveLocked(site: String, username: String, password: String, error: (String) -> Unit) {
        val host = siteToHost(site) ?: return error("Not a site")
        if (password.isEmpty()) return error("Password needed")
        val u = ui ?: return
        u.authenticate("Save $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    quick.saveLocked(host, username, password)
                    onMain { stack.clear(); show(Screen.Home(note = "Saved. Joins the vault at next unlock.")) }
                } catch (e: Exception) {
                    Log.w(TAG, "locked save: ${e::class.java.simpleName}")
                    onMain { error("Not saved") }
                }
            }
        }
    }

    // ------------------------------------------------------- open in app: save

    /** A browser's save request (from the autofill service): the Add flow, prefilled. */
    fun openSave(site: String, username: String, password: String) {
        when {
            vault != null -> { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Edit(null, site, username, password)) }
            hasVault() -> openAddLocked(site, username, password)
            else -> {}
        }
    }

    // --------------------------------------------------------------- settings

    val deviceId: Int? get() = try { store.load()?.deviceId } catch (e: Exception) { null }

    /** Delete vault: this device only. */
    fun deleteVault() {
        lock()
        io.execute {
            store.wipe()
            try { deleteKeys() } catch (e: Exception) { Log.w(TAG, "deleteKeys", e) }
            hasVaultCache = null
            onMain { home() }
        }
    }

    fun entries(): List<Entry> = vault?.contents?.entries ?: emptyList()

    companion object {
        const val NO_WIFI = "No Wi-Fi. Join the Mac's network"

        @Volatile private var instance: Controller? = null
        fun get(context: Context): Controller =
            instance ?: synchronized(this) { instance ?: Controller(context).also { instance = it } }
    }
}
