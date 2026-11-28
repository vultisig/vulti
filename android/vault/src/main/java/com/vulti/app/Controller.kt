// App-scoped state machine between the screens and the engine (APP-UI.md).
// Lives in the process, not the activity, so it survives activity
// recreation. All state changes happen on the main thread; network and
// crypto run on worker threads.
//
// The phone keeps no list of its vaults (APP-PROTOCOL.md "Vaults on a
// device"). A vault name exists here only in memory: on the screens that show
// it and with the open slot while that vault is unlocked. It must never be
// logged, saved, put in an Intent or left on the back stack.
//
// The decoy vault ("The decoy vault"): any name that is not the vault's opens
// its decoy vault, which looks exactly like a real vault: the same screens,
// words and controls, before and after the unlock. Whether the unlocked vault
// is the decoy is known only from VaultSession.isDecoy, in memory while it is
// unlocked: it is never logged, saved, put in an Intent or in saved instance
// state, and it is not part of what the screens are given (UiState). It only
// decides what Delete vault does behind the same look (see deleteVault), and
// where a browser's Save goes.
package com.vulti.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.vulti.app.ui.DeviceRow
import com.vulti.app.ui.FilePreview
import com.vulti.app.ui.NO_PREVIEW
import com.vulti.engine.AutoSync
import com.vulti.engine.AutoSyncListener
import com.vulti.engine.Engine
import com.vulti.engine.GetThrottle
import com.vulti.engine.tooManyTries
import com.vulti.engine.Kind
import com.vulti.engine.Preview
import com.vulti.engine.EngineListener
import com.vulti.engine.Link
import com.vulti.engine.Located
import com.vulti.engine.LinkListener
import com.vulti.engine.NotApprovedException
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.Scanned
import com.vulti.engine.Sort
import com.vulti.engine.Stage
import com.vulti.engine.VaultSession
import com.vulti.engine.Vaults
import com.vulti.engine.previewOf
import com.vulti.engine.readScan
import com.vulti.engine.siteToHost
import com.vulti.engine.getQuery
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PasskeyIdentity
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.VaultContents
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.maxFileSize
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.normalizeVaultName
import java.util.concurrent.Executors

private const val TAG = "Vulti"

sealed class Screen {
    object Scan : Screen()
    /** Unlock, as host: which vault? The typed name lives in the field only. */
    object VaultName : Screen()
    /** This phone has neither a vault nor a decoy vault: "No vault on this phone", with Scan. */
    object NoVault : Screen()
    /** Working. `title` and `hint` say what is happening or what to do next. */
    data class Busy(val title: String? = null, val hint: String? = null, val done: Boolean = false) : Screen()
    /** Host: the unlock QR. */
    data class ShowCode(val qr: String, val title: String = "Scan with your other device") : Screen()
    /** Owner, unlocked: the share QR ("Scan with their phone"). Not a secret: it names no vault. */
    data class ShareCode(val qr: String) : Screen()
    /** Owner: a new phone scanned the share QR: "Share with <name>?", Share / Don't. */
    data class ShareAsk(val name: String) : Screen()
    /** Denied or failed: a cross with one line, and "Done". */
    data class Result(val ok: Boolean, val line: String, val hint: String? = null) : Screen()
    /** Locked home: Scan and Unlock; Get and Add when this phone has a main vault. */
    data class Home(val found: Found? = null, val notFound: String? = null, val note: String? = null) : Screen()
    /**
     * Locked Add, or with [edit] a locked Edit of a found login: username,
     * password and notes can change; [totp] is kept. [shared]: an Edit of a
     * login from the shared logins, which goes to their owner.
     */
    data class AddLocked(val site: String = "", val username: String = "", val password: String = "",
                         val edit: Boolean = false, val totp: Totp? = null, val notes: String = "",
                         val shared: Boolean = false) : Screen()
    // Unlocked
    object VaultList : Screen()
    /** [note]: one line under a file's buttons ("No preview. Use Export"). */
    data class Detail(val id: String, val note: String? = null) : Screen()
    /** id == null: "+" (new entry), with optional prefill. */
    data class Edit(val id: String?, val site: String = "", val username: String = "", val password: String = "",
                    val totp: Totp? = null) : Screen()
    /** An otpauth:// setup link: which login the code goes on, or a new one. */
    data class AddCode(val totp: Totp) : Screen()
    /** "+", File, after the picker: the form for the picked file, or only "Too large. 16 MB at most". */
    data class AddFile(val name: String, val size: Long, val tooLarge: Boolean = false) : Screen()
    /** Open: the file shown inside Vulti (Controller.preview). */
    data class Preview(val id: String) : Screen()
    object Pending : Screen()
    object SettingsPage : Screen()
}

/** What Get was asked for and what it found, each login with its own site. */
data class Found(val site: String, val logins: List<FoundLogin>)

/** What the activity provides: biometrics, and a way to close itself. */
interface Ui {
    /** BiometricPrompt (strong biometric or device credential). done(true) only on success. */
    fun authenticate(title: String, done: (Boolean) -> Unit)
    /** The system file picker (one file); the answer comes back in [Controller.filePicked]. False: none could open. */
    fun pickFile(): Boolean
    /** The system "save as" dialog; the answer comes back in [Controller.exported]. */
    fun exportFile(name: String, mime: String): Boolean
    /** The system's notification permission question (Android 13+), for the daily reminder. */
    fun askNotifications() {}
}

class Controller private constructor(context: Context) {
    val app: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor() // protocol runs (block for a long time)
    private val io = Executors.newSingleThreadExecutor()     // vault edits, quick store, files
    /** Vault slots are derived with the quick key, so always right after an approval. */
    private val vaults = Vaults(FileStore(app), QuickKey)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Approval lasts a little less than the key's own window, so the app never asks the key outside it. */
    private val throttlePrefs = app.getSharedPreferences("throttle", Context.MODE_PRIVATE)
    val quick = QuickTier(vaults, QuickKey, (QuickKey.WINDOW_S - 1) * 1000L,
        throttle = GetThrottle(
            load = { throttlePrefs.getString("get", null) },
            save = { throttlePrefs.edit().putString("get", it).commit() },
            clock = { android.os.SystemClock.elapsedRealtime() / 1000.0 }),
        // A device package from automatic sync is sealed to the quick key's public half.
        publicKey = QuickKey::publicKey)

    @Volatile private var engine: Engine? = null
    @Volatile private var hasMainCache: Boolean? = null
    private class Cached(val from: String?)
    /** The owner's name while this phone is a member (its membership's `from`); read once per change. */
    @Volatile private var sharedByCache: Cached? = null

    var vault: VaultSession? = null
        private set
    var link: Link? = null
        private set

    var screen: Screen = Screen.Home()
        private set
    private val stack = ArrayDeque<Screen>()

    var ui: Ui? = null
    /** full = the screen changed; otherwise only data on it (list, link status). */
    var onChange: ((full: Boolean) -> Unit)? = null

    // List state kept across navigation.
    var query = ""
    var sort = Sort.NAME
    var kind = Kind.ALL

    // Files. All of it is dropped when the screen it belongs to goes, and at lock.
    /** The picked file, read for the Add form. Plaintext: in memory only, while the form is up. */
    private class Picked(val name: String, val mime: String, val bytes: ByteArray)
    private var picked: Picked? = null
    /** What the preview screen shows. */
    var preview: FilePreview? = null
        private set
    /** Blob ids on this device (computed off the main thread after each change). */
    @Volatile var held: Set<String> = emptySet()
        private set
    /** The file being exported while the "save as" dialog is up. */
    private var exportId: String? = null
    /**
     * The system picker or "save as" dialog is in front of Vulti: that is not
     * the app going to the background, so the vault stays unlocked (the idle
     * auto-lock still runs).
     */
    @Volatile private var inSystemDialog = false

    init {
        // On every phone, with or without a vault: the decoy slots, and the quick
        // key ahead of the first approval (StrongBox key generation is slow).
        io.execute {
            try { vaults.ensureSlots() } catch (e: Exception) { Log.w(TAG, "slots: ${e::class.java.simpleName}") }
            // An earlier member's files go beside a vault of its own.
            try { vaults.moveMembershipAside(); hasMainCache = null } catch (e: Exception) { Log.w(TAG, "member: ${e::class.java.simpleName}") }
            try { QuickKey.ensure() } catch (e: Exception) { Log.w(TAG, "quick key: ${e::class.java.simpleName}") }
            try { Reminder.update(app) } catch (e: Exception) { Log.w(TAG, "reminder: ${e::class.java.simpleName}") }
        }
    }

    // ------------------------------------------------------- automatic sync
    // APP-PROTOCOL.md "Automatic sync": with the app in front, an unlocked vault
    // is offered on the network, and this phone finds its own vault's other
    // devices and its owner's. Never a prompt, a sound or a notification.

    /** All automatic-sync calls run here, in order (the identity key may be slow the first time). */
    private val autoExec = Executors.newSingleThreadExecutor()
    /** Links automatic sync made while this vault is unlocked (the unlock's own is [link]). */
    private val autoLinks = java.util.concurrent.CopyOnWriteArrayList<Link>()

    private val autoListener = object : AutoSyncListener {
        /** On the automatic-sync thread, before the link starts: listen now, show it on main. */
        override fun onLink(link: Link) {
            val v = vault ?: return
            link.listeners.add(object : LinkListener {
                override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                    data()
                    val me = deviceId
                    if (linked && syncedAtMs > 0 && me != null) io.execute {
                        if (vault === v) runCatching { v.noteSynced(me, deviceName, syncedAtMs / 1000) }
                    }
                }
            })
            autoLinks.add(link)
            data()
        }
        /** A locked phone of the vault: its saves were taken; the next Get uses the package. */
        override fun onDeviceSynced(atMs: Long) {
            try { Reminder.update(app) } catch (_: Exception) {}
            data()
        }
        override fun onMemberUpdated(atMs: Long) {
            prefs.edit().putLong("member_updated", atMs).apply()
            try { Reminder.update(app) } catch (_: Exception) {}
            data()
        }
        override fun onNoLongerShared() {
            hasMainCache = null
            sharedByCache = null
            sharedSites = null
            withMeOnly = false
            prefs.edit().remove("member_updated").apply()
            onMain { if (vault == null && screen is Screen.Home) show(Screen.Home()) else data() }
        }
    }

    private val autoSync: AutoSync by lazy {
        AutoSync(KeystoreIdentity.getOrCreate(), vaults, NsdSyncAdvertiser(app), NsdSyncBrowser(app), deviceName, autoListener,
            deviceKey = QuickKey::publicKey).also { a -> a.log = { Log.i(TAG, "auto: $it") } }
    }

    private fun auto(body: (AutoSync) -> Unit) = autoExec.execute {
        try { body(autoSync) } catch (e: Exception) { Log.w(TAG, "auto: ${e::class.java.simpleName}") }
    }

    /** A QR session comes first: automatic connections wait while one runs. */
    private fun qrRunning(on: Boolean) = auto { it.paused = on; if (!on) it.refresh() }

    /** The linked device's name ("Linked to <name>"): the unlock's link or one automatic sync made. */
    fun linkedTo(): String? = (listOfNotNull(link) + autoLinks).firstOrNull { it.linked }?.peerName

    /** When the last delta came over any link (ms, 0 = never): "Synced <time>". */
    fun syncedAtMs(): Long = (listOfNotNull(link) + autoLinks).maxOfOrNull { it.syncedAtMs } ?: 0L

    /** A member: when its owner's logins last came (ms, 0 = never), "Updated <time>". */
    fun sharedUpdatedMs(): Long = if (sharedBy() == null) 0L else prefs.getLong("member_updated", 0L)

    /** Settings, "Remind me about unsynced passwords" (this device only). */
    var remindUnsynced: Boolean
        get() = Reminder.enabled(app)
        set(v) {
            prefs.edit().putBoolean("remind_unsynced", v).apply()
            io.execute { try { Reminder.update(app) } catch (_: Exception) {} }
        }

    val deviceName: String by lazy {
        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    // ------------------------------------------------------------ navigation

    private fun onMain(body: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) body() else main.post(body)
    }

    private fun show(s: Screen) = onMain {
        // A decrypted preview and a picked file live only as long as their screen.
        if (s !is Screen.Preview) dropPreview()
        if (s !is Screen.AddFile) picked = null
        if (s !is Screen.Edit) saveToMain = false
        screen = s
        // The join picture lasts to the end of its run's screens.
        if (s is Screen.Home || s == Screen.VaultList || (s is Screen.Result && !s.ok)) join = null
        onChange?.invoke(true)
    }

    private fun dropPreview() {
        preview?.close()
        preview = null
    }

    private fun data() = onMain { onChange?.invoke(false) }

    /** Get, Add, Fill and Save work while locked: a main vault, or logins someone shared with this phone. */
    fun hasMain(): Boolean = hasMainCache ?: (try { vaults.hasMain() || vaults.sharedVault() != null } catch (e: Exception) { false })
        .also { hasMainCache = it }

    /** A vault of this phone's own (not only shared logins). */
    fun hasOwnVault(): Boolean = try { vaults.hasMain() } catch (e: Exception) { false }

    val isUnlocked get() = vault != null

    /** The main vault's passkeys as the system lists them (no key needed). */
    fun passkeyList(): List<PasskeyIdentity> = try { vaults.passkeys() } catch (e: Exception) { emptyList() }

    /**
     * Where a new passkey goes besides the quick store: straight into the main
     * vault while it is the one unlocked here, otherwise (null) its inbox.
     */
    fun passkeyTarget(): ((Entry) -> Unit)? {
        val v = vault ?: return null
        if (!v.ready || v.isDecoy || !vaults.isMain(v.vaultBytes)) return null
        return { v.addAll(listOf(it)) }
    }

    /** There is no "No vault" screen: the phone cannot know, so it always starts on the locked home. */
    private fun base(): Screen = if (vault != null) Screen.VaultList else Screen.Home()

    /** Back to the base screen of the current state. */
    fun home() { stack.clear(); show(base()) }

    private fun push(s: Screen) { stack.addLast(screen); show(s) }

    /** System back. Returns false when the activity should close. */
    fun back(): Boolean {
        when (val s = screen) {
            Screen.VaultList -> return false
            is Screen.Home -> if (s.found != null || s.notFound != null || s.note != null) show(Screen.Home()) else return false
            Screen.Scan, is Screen.Busy, is Screen.ShowCode, is Screen.ShareCode, is Screen.ShareAsk -> cancel()
            Screen.VaultName, Screen.NoVault, is Screen.Result -> home()
            else -> {
                val prev = stack.removeLastOrNull()
                if (prev == null || (prev is Screen.Detail && vault?.entry(prev.id) == null)) home()
                else show(if (prev is Screen.Detail) prev.copy(note = null) else prev)
            }
        }
        return true
    }

    // ------------------------------------------------- scan / setup / unlock

    /** Not pushed: the screens that lead here may hold a vault name, and back from Scan goes home anyway. */
    fun startScan() { stack.clear(); show(Screen.Scan) }

    private val listener = object : EngineListener {
        override fun onStage(stage: Stage) = show(when (stage) {
            Stage.WAITING_FOR_OTHER_PHONE -> Screen.Busy("Paired", "Now scan the Mac with your other phone", done = true)
            Stage.CREATING_VAULT -> Screen.Busy("Creating vault")
        })
        override fun onFinding(device: String) = show(Screen.Busy("Finding $device"))
        override fun onUnlocking(peerName: String) = show(Screen.Busy("Unlocking with $peerName"))
        override fun onRenaming(newName: String) {
            // Like setup, a rename waits for the other phone: it keeps running in the background.
            runningSetup = true
            show(Screen.Busy("Renaming vault", "New name: $newName"))
        }
        override fun onAdding(hostName: String) {
            // Add device: the host now waits for the new device to scan, so it keeps running in the background.
            runningSetup = true
            show(Screen.Busy("Adding a device", "Now scan $hostName with the new device"))
        }
        override fun onAddingThisPhone() = show(Screen.Busy("Adding this phone"))
        override fun onAddQr(step: Int, qr: String) =
            show(Screen.ShowCode(qr, if (step == 1) "Scan with your other device" else "Now scan with the new device"))
        override fun onAddWorking() = show(Screen.Busy("Adding the new device"))
        override fun onJoin(progress: com.vulti.engine.JoinProgress) = onMain { join = progress; data() }
        override fun onQr(qr: String) = show(Screen.ShowCode(qr))
        override fun onGuestConnected() = show(Screen.Busy("Unlocking"))
        /** Share guest: the package is here; its one approval ("Get shared logins?"), asked now so the owner's answer can take its time. */
        override fun onShareApproval() = onMain {
            val e = engine
            val u = ui
            if (e == null || u == null) { e?.approveShare(false); return@onMain }
            u.authenticate("Get shared logins?") { ok ->
                if (ok) quick.approved()
                e.approveShare(ok)
            }
        }
    }

    private fun newEngine(l: EngineListener = listener) =
        Engine(KeystoreIdentity.getOrCreate(), vaults, NsdHubFinder(app), NsdAdvertiser(app), deviceName, l,
            quick = quick, deviceKey = QuickKey::publicKey)

    /**
     * A scanned code carries the vault's name. One approval ("Unlock <vault>?",
     * "Add vault <vault>?" or, for the new phone in Add device, "Add this
     * phone to <vault>?") finds the vault for that name (the vault with that
     * name, or for any other name the decoy vault), counts as the quick-tier
     * approval, and is the only question of the whole run.
     */
    fun scanned(text: String) {
        val scan = try { readScan(text) } catch (e: Exception) { null }
        val setup = scan?.purpose == SessionPurpose.PAIR
        if (scan?.purpose == SessionPurpose.SHARE) { joinShare(scan); return }
        val joining = scan?.purpose == SessionPurpose.RESHARE
        if (scan == null || (!setup && !joining && scan.purpose != SessionPurpose.UNLOCK)) {
            show(Screen.Result(false, "Not a Vulti code")); return
        }
        val u = ui ?: return home()
        show(Screen.Busy())
        val question = when {
            setup -> "Add vault ${scan.vaultName}?"
            joining -> "Add this phone to ${scan.vaultName}?"
            else -> "Unlock ${scan.vaultName}?"
        }
        u.authenticate(question) { ok ->
            if (!ok) { home(); return@authenticate }
            quick.approved()
            // Both wait on the Mac for another phone, so both keep running in the background.
            run(setup || joining, scan.vaultName) { e, at ->
                when {
                    // One vault per phone: a new one only when it has neither a vault nor a decoy vault.
                    (setup || joining) && !at.isEmpty -> refuse(at, Screen.Result(false, "Already set up"))
                    !setup && !joining && !at.hasVault -> refuse(at, Screen.NoVault)
                    else -> {
                        if (setup) show(Screen.Busy("Finding Mac"))
                        if (joining) show(Screen.Busy("Finding your device"))
                        e.answer(scan, at)
                    }
                }
            }
        }
    }

    /** Unlock (host): first the vault's name, on its own screen. */
    fun startUnlock() { stack.clear(); show(Screen.VaultName) }

    /**
     * Host: the typed name, then biometrics, then the QR, whatever was typed:
     * the vault's name shows the vault's code, any other name the decoy
     * vault's. Only a phone with no vault at all says "No vault on this phone".
     */
    fun unlock(typed: String, error: (String) -> Unit) {
        val name = try { normalizeVaultName(typed) } catch (e: Exception) { return error("Not a vault name") }
        val u = ui ?: return
        u.authenticate("Unlock $name?") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            show(Screen.Busy())
            run(false, name) { e, at ->
                if (!at.hasVault) refuse(at, Screen.NoVault) else e.host(at)
            }
        }
    }

    /**
     * Settings, Add device: a new device takes the place of a lost one. The
     * other device that still has the vault scans this phone's first code,
     * then the new device the second. The vault locks first (its key share is
     * about to change) and is found again under its name, under the approval.
     */
    fun addDevice() {
        val v = vault ?: return
        val name = v.slot.name
        val u = ui ?: return
        u.authenticate("Add a device") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            lock()
            show(Screen.Busy())
            run(true, name) { e, at ->
                if (!at.hasVault) refuse(at, Screen.NoVault) else e.addDevice(at)
            }
        }
    }

    /** End a run before it starts, on a screen of its own. */
    private fun refuse(at: Located, screen: Screen): Outcome? {
        at.close()
        show(screen)
        return null
    }

    @Volatile private var running = false
    @Volatile private var runningSetup = false
    /** Setup and Add device: who has joined, for the three-dot picture. */
    @Volatile var join: com.vulti.engine.JoinProgress? = null
        private set
    @Volatile private var cancelRequested = false
    /** Set by VultiApp: some Vulti activity is started. */
    @Volatile var foreground = false
        set(v) {
            val was = field
            field = v
            if (v != was) auto { if (v) it.start() else it.stop() }
        }

    /**
     * Call right after an approval: what [vaultName] finds here (its slot and
     * the decoy slot, two key operations) is derived first, inside the quick
     * key's window. [body] returns null when it has already shown its own screen.
     */
    private fun run(setup: Boolean, vaultName: String, body: (Engine, Located) -> Outcome?) {
        running = true
        runningSetup = setup
        cancelRequested = false
        join = null
        qrRunning(true)
        worker.execute {
            val outcome = try {
                // A vault from before slots existed moves into its slot under this same approval.
                try { vaults.migrateLegacy() } catch (e: Exception) { Log.w(TAG, "migrate: ${e::class.java.simpleName}") }
                val at = vaults.locate(vaultName)
                val e = newEngine()
                engine = e
                if (cancelRequested) { at.close(); Outcome.Cancelled } else body(e, at)
            } catch (t: Throwable) {
                // The class only: a message could carry the vault's name.
                Log.e(TAG, "engine: ${t::class.java.simpleName}")
                Outcome.Failed(if (t is VultiException.DeviceKey) "not approved" else "failed")
            } finally {
                engine = null
                running = false
                runningSetup = false
                hasMainCache = null
                sharedByCache = null
                qrRunning(false)
                try { Reminder.update(app) } catch (_: Exception) {}
            }
            if (outcome != null) Log.i(TAG, "outcome: $outcome")
            onMain {
                when (outcome) {
                    null -> {}
                    is Outcome.SetupDone -> home()
                    is Outcome.Unlocked -> {
                        adopt(outcome)
                        if (!foreground) lock() // finished after the app went to the background
                    }
                    // The phone stays locked. The new name is on this screen only, until Done or the background.
                    is Outcome.Renamed -> { stack.clear(); show(Screen.Result(true, "Renamed", "Unlock with ${outcome.newName} from now on")) }
                    // Add device. Every device ends locked.
                    is Outcome.Added, is Outcome.AddedDevice -> { stack.clear(); show(Screen.Result(true, "Device added", "Your lost device can no longer unlock the vault")) }
                    is Outcome.AddedHere -> { stack.clear(); show(Screen.Result(true, "Phone added", "Unlock with one of your devices to bring your passwords over")) }
                    is Outcome.Denied -> show(Screen.Result(false, "Denied"))
                    is Outcome.Cancelled -> home()
                    is Outcome.Failed -> show(Screen.Result(false, failureLine(outcome.reason, setup)))
                    // Only from the share runs below.
                    is Outcome.SharedWith, is Outcome.SharedBy, Outcome.NotShared, Outcome.NoLongerShared -> home()
                }
            }
        }
    }

    var onWifi: () -> Boolean = { true }

    fun failureLine(reason: String, setup: Boolean): String = when (reason) {
        "no hub found" -> if (!onWifi()) NO_WIFI else if (setup) "Mac not found. Same Wi-Fi? Vulti open?" else "Not found. Same Wi-Fi? Vulti open?"
        "no vault" -> "No vault on this phone"
        "name in use", "not a vault name" -> "Not renamed"
        "unknown device" -> "Not one of this vault's devices"
        "challenge does not match this vault" -> "A different vault"
        "hub did not answer" -> "No answer"
        "connection closed" -> "Connection lost"
        "not a Vulti code", "not an unlock code", "wrong code type" -> "Not a Vulti code"
        // Sharing (APP-UI.md "Sharing").
        "member" -> "Already set up"
        "own vault" -> "This is your own vault"
        "not a member" -> "Not shared"
        "not approved" -> "Not approved"
        else -> reason.replaceFirstChar { it.uppercase() }
    }

    fun cancel() {
        val e = engine
        when {
            e != null -> e.cancel()
            running -> cancelRequested = true // the slot or the engine is still being made
            else -> home()
        }
    }

    // ---------------------------------------------------------- unlocked

    private fun adopt(u: Outcome.Unlocked) {
        vault = u.vault
        link = u.link
        decoyOnly = false
        sharedOnly = false
        // Every unlock, real or decoy, leaves the same trace in the files.
        io.execute { try { vaults.level() } catch (e: Exception) { Log.w(TAG, "level: ${e::class.java.simpleName}") } }
        // A phone has one real vault, and it is the one Get and Add use.
        // Done here, before the first contents arrive, so the quick store is built from it.
        if (!u.vault.isDecoy) try { vaults.setMain(u.vault.vaultBytes) } catch (e: Exception) { Log.w(TAG, "main: ${e::class.java.simpleName}") }
        hasMainCache = null
            sharedByCache = null
        held = emptySet()
        u.vault.listeners.add(object : VaultSession.Listener {
            // Both run on the thread that made the change (io or the link), never on main.
            override fun onContents(contents: VaultContents) {
                if (vault !== u.vault) return
                refreshQuick(contents)
                held = u.vault.heldBlobs()
                data()
            }
            /** A file arrived over the link: its row and detail say "On this device" now. */
            override fun onBlobStored(id: String) {
                if (vault !== u.vault) return
                held = u.vault.heldBlobs()
                data()
            }
        })
        u.link.listeners.add(object : LinkListener {
            override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                data()
                // Synced: record it in the vault for the other devices' Settings.
                val me = deviceId
                if (linked && syncedAtMs > 0 && me != null) io.execute {
                    if (vault === u.vault) runCatching { u.vault.noteSynced(me, deviceName, syncedAtMs / 1000) }
                }
            }
        })
        u.link.start()
        autoLinks.clear()
        auto { it.setUnlocked(u.vault, u.link) }
        // If no initial delta arrives (link dropped at once), show the list anyway.
        main.postDelayed({ io.execute { if (vault === u.vault) u.vault.ensureReady() } }, 5_000)
        touch()
        stack.clear()
        show(Screen.VaultList)
        pendingCode?.let { pendingCode = null; push(Screen.AddCode(it)) }
    }

    private fun refreshQuick(contents: VaultContents) {
        val v = vault ?: return
        if (!v.ready || v.isDecoy) return
        // Only the main vault feeds the quick store; QuickTier ignores any other.
        try { quick.noteEntries(v.vaultBytes, contents.entries) } catch (e: Exception) { return }
        io.execute {
            try { quick.rebuildIfApproved() } catch (e: Exception) { Log.w(TAG, "quick rebuild: ${e::class.java.simpleName}") }
        }
    }

    fun openDetail(id: String) = push(Screen.Detail(id))
    fun openEdit(id: String?) = push(Screen.Edit(id))
    fun openPending() = push(Screen.Pending)
    fun openSettings() = push(Screen.SettingsPage)

    /** Save from the entry form ("+" or Edit). */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quickAccess: Boolean, totp: Totp?, error: (String) -> Unit) {
        val v = vault ?: return
        val host = siteToHost(site) ?: return error("Not a site")
        val alsoForMain = id == null && saveToMain
        io.execute {
            try {
                // Save never uses the decoy vault: the login also waits for the main vault (no key needed).
                if (alsoForMain) try { quick.saveForMain(host, username, password); Reminder.update(app) } catch (e: Exception) {}
                val old = id?.let { v.entry(it) }
                val saved = if (old != null) v.edit(old, host, username, password, notes, quickAccess, totp)
                else v.add(host, username, password, notes, quickAccess, totp)
                onMain { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) }
            } catch (e: Exception) {
                onMain { error(e.message ?: "Not saved") }
            }
        }
    }

    // ------------------------------------------------- one-time-code setup links

    /** An otpauth:// link that arrived while locked. Memory only. */
    private var pendingCode: Totp? = null

    /**
     * A site's "set up two-factor" link or QR, opened with Vulti. Unlocked: pick
     * the login it belongs to. Locked: held until the next unlock.
     */
    fun receiveOtpauth(uri: String) {
        val t = try { parseOtpauth(uri) } catch (e: Exception) { null } ?: return
        stack.clear()
        if (vault != null) {
            stack.addLast(Screen.VaultList)
            show(Screen.AddCode(t))
        } else {
            pendingCode = t
            show(Screen.Home(note = "Unlock to finish adding the code."))
        }
    }

    /** Puts the code on login [id], replacing any code it had. */
    fun addCode(id: String, totp: Totp) {
        val old = vault?.entry(id) ?: return
        saveEntry(id, old.host, old.username, old.password, old.notes, old.quick, totp) {}
    }

    /** The + form, with the code and what the link says filled in. */
    fun newLoginWithCode(totp: Totp) {
        val name = totp.issuer.lowercase().filter { !it.isWhitespace() }
        val site = if (name.isEmpty() || name.contains('.')) name else "$name.com"
        stack.clear()
        stack.addLast(Screen.VaultList)
        show(Screen.Edit(null, site, totp.account, "", totp))
    }

    // ------------------------------------------------------------- decoy

    /** The list's filter pill is on its "decoy" segment. Back to everything at lock. */
    var decoyOnly = false

    /** Ids of the logins marked "Show in decoy" (the row label and the switch). */
    fun decoyIds(): Set<String> = vault?.decoyIds() ?: emptySet()

    /** "Show in decoy", Add to decoy, Remove from decoy. No confirmation. Never for a file. The same in either vault. */
    fun setInDecoy(id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                if (e.file == null) v.setInDecoy(e, on)
            } catch (e: Exception) {
                Log.w(TAG, "entry: ${e::class.java.simpleName}")
            }
            data()
        }
    }

    // ----------------------------------------------------------- sharing
    // APP-UI.md "Sharing"; APP-PROTOCOL.md "Sharing". The owner's side works on
    // the unlocked vault, real or decoy, each with its own state.

    /** The list's filter pill is on its "shared" segment. Never together with [decoyOnly]. Back to everything at lock. */
    var sharedOnly = false

    /** The pill's "with me" segment: the sites someone shared with this phone. Back to everything at lock. */
    var withMeOnly = false
    /** Those sites, names only; null until loaded. */
    @Volatile var sharedSites: List<String>? = null
        private set
    /** No package to list them from (one taken before packages were kept). */
    @Volatile var sharedSitesMissing = false
        private set

    /**
     * Opens the last package taken (one key operation) under the unlock's
     * approval while it is fresh, else after asking again.
     */
    fun loadSharedSites(ask: Boolean = true) {
        if (vault == null || sharedBy() == null) return
        io.execute {
            try {
                val sites = quick.sharedSites()
                sharedSites = sites ?: emptyList()
                sharedSitesMissing = sites == null
                data()
            } catch (e: NotApprovedException) {
                if (ask) onMain { ui?.authenticate("Show shared sites") { ok -> if (ok) { quick.approved(); loadSharedSites(false) } } }
            } catch (e: Exception) {
                Log.w(TAG, "shared sites: ${e::class.java.simpleName}")
            }
        }
    }

    /** Ids of the logins other people get (the row label, the switch and the filter). */
    fun sharedIds(): Set<String> = try { vault?.sharedIds() ?: emptySet() } catch (e: Exception) { emptySet() }

    /** "Share all logins" is on. */
    fun shareAll(): Boolean = vault?.sharedState()?.all == true

    /** "Shared with": phones and Mac accounts. */
    fun members(): List<SharedMember> = vault?.sharedState()?.members ?: emptyList()

    /** What members get now, as a digest: a member whose `synced` equals it is up to date. "" when locked. */
    fun sharedDigest(): String = try { vault?.currentSharedDigest() ?: "" } catch (e: Exception) { "" }

    /** Share / Stop sharing on a row, the "Shared" switch on the detail. No confirmation. Never for a file. */
    fun setShared(id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                if (e.file == null) v.setShared(e, on)
            } catch (e: Exception) {
                Log.w(TAG, "share: ${e::class.java.simpleName}")
            }
            data()
        }
    }

    fun setShareAll(on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setShareAll(on) } catch (e: Exception) { Log.w(TAG, "share all: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** Remove, after "Stop sharing with <name>?". */
    fun removeMember(id: String) {
        val v = vault ?: return
        io.execute {
            try { v.removeMember(id) } catch (e: Exception) { Log.w(TAG, "remove member: ${e::class.java.simpleName}") }
            data()
        }
    }

    /**
     * Settings, "Share with a phone": the share QR, then "Share with <name>?"
     * for a new phone, then "Shared with <name>". A phone that is already a
     * member gets its update with no question. Needs no approval: the vault is
     * unlocked, and the package is sealed with the member's public key.
     */
    fun startShareHost() {
        val v = vault ?: return
        if (running) return
        running = true
        runningSetup = false
        cancelRequested = false
        push(Screen.Busy())
        qrRunning(true)
        val l = object : EngineListener {
            override fun onQr(qr: String) = onMain { if (vault === v) show(Screen.ShareCode(qr)) }
            override fun onShareAsk(name: String) = onMain { if (vault === v) show(Screen.ShareAsk(name)) }
        }
        worker.execute {
            val outcome = try {
                val e = newEngine(l)
                engine = e
                if (cancelRequested) Outcome.Cancelled else e.hostShare(v)
            } catch (t: Throwable) {
                Log.e(TAG, "share host: ${t::class.java.simpleName}")
                Outcome.Failed("failed")
            } finally {
                engine = null
                running = false
                qrRunning(false)
            }
            Log.i(TAG, "outcome: $outcome")
            onMain {
                if (vault !== v) return@onMain
                when (outcome) {
                    is Outcome.SharedWith -> show(Screen.Result(true, "Shared with ${outcome.name}"))
                    is Outcome.Failed -> show(Screen.Result(false, failureLine(outcome.reason, false)))
                    // Cancel, or Don't: back to Settings.
                    else -> { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.SettingsPage) }
                }
            }
        }
    }

    /** The owner's answer to "Share with <name>?". */
    fun answerShare(share: Boolean) {
        val e = engine ?: return
        show(Screen.Busy())
        e.answerShare(share)
    }

    /** The owner's name while this phone is a member: the locked home's "Shared by <name>". */
    fun sharedBy(): String? = (sharedByCache ?: Cached(try { vaults.membership()?.from } catch (e: Exception) { null })
        .also { sharedByCache = it }).from

    /**
     * A scanned share QR, on a locked phone. The one approval ("Get shared
     * logins?") comes when the package arrives (listener.onShareApproval) and
     * covers opening it and rebuilding the quick store. A phone with a vault
     * of its own is refused before anything starts.
     */
    private fun joinShare(scan: Scanned) {
        if (ui == null) return home()
        show(Screen.Busy())
        kotlin.run {
            running = true
            runningSetup = false
            cancelRequested = false
            qrRunning(true)
            worker.execute {
                val outcome = try {
                    val e = newEngine()
                    engine = e
                    if (cancelRequested) Outcome.Cancelled else e.joinShare(scan.qr)
                } catch (t: Throwable) {
                    Log.e(TAG, "share: ${t::class.java.simpleName}")
                    Outcome.Failed(if (t is VultiException.DeviceKey) "not approved" else "failed")
                } finally {
                    engine = null
                    running = false
                    hasMainCache = null
                    sharedByCache = null
                    sharedSites = null
                    qrRunning(false)
                }
                if (outcome is Outcome.SharedBy) prefs.edit().putLong("member_updated", System.currentTimeMillis()).apply()
                Log.i(TAG, "outcome: $outcome")
                onMain {
                    stack.clear()
                    when (outcome) {
                        is Outcome.SharedBy -> show(Screen.Result(true, if (outcome.updated) "Updated" else "Shared by ${outcome.from}"))
                        Outcome.NotShared -> show(Screen.Result(false, "Not shared"))
                        Outcome.NoLongerShared -> show(Screen.Result(false, "No longer shared"))
                        is Outcome.Failed -> show(Screen.Result(false, failureLine(outcome.reason, false)))
                        else -> home()
                    }
                }
            }
        }
    }

    /** Leave, after "Remove the shared logins from this device?": the membership, the published vault, the quick store and the inbox. */
    fun leave() {
        io.execute {
            try { vaults.leave() } catch (e: Exception) { Log.w(TAG, "leave: ${e::class.java.simpleName}") }
            prefs.edit().remove("member_updated").apply()
            auto { it.refresh() }
            try { Reminder.update(app) } catch (_: Exception) {}
            hasMainCache = null
            sharedByCache = null
            sharedSites = null
            withMeOnly = false
            // Unlocked: back to the vault list; locked: the home screen.
            onMain { if (vault != null) data() else { stack.clear(); show(Screen.Home()) } }
        }
    }

    // ------------------------------------------------------------- files

    /** "+", File. */
    fun pickFile() {
        val u = ui ?: return
        if (vault == null) return
        inSystemDialog = true
        if (!u.pickFile()) inSystemDialog = false
    }

    /** The picker's answer (null: cancelled). Over 16 MB is refused before reading where the provider gives the size. */
    fun filePicked(uri: Uri?) {
        inSystemDialog = false
        val v = vault ?: return
        if (uri == null) return
        io.execute {
            val r = app.contentResolver
            val (name, size) = try {
                r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (!c.moveToFirst()) null
                    else {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) }
                        val sz = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }
                        n to sz
                    }
                } ?: (null to null)
            } catch (e: Exception) { null to null }
            val fileName = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
            val max = maxFileSize().toLong()
            if (size != null && size > max) {
                onMain { if (vault === v) push(Screen.AddFile(fileName, size, tooLarge = true)) }
                return@execute
            }
            // No size from the provider: read at most one byte more than allowed.
            val bytes = try {
                r.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream(size?.toInt()?.coerceAtLeast(0) ?: 64 * 1024)
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (total <= max) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toByteArray()
                }
            } catch (e: Exception) {
                Log.w(TAG, "pick: ${e::class.java.simpleName}")
                null
            }
            onMain {
                if (vault !== v) return@onMain
                when {
                    bytes == null -> {} // unreadable: the list stays
                    bytes.size > max -> push(Screen.AddFile(fileName, bytes.size.toLong(), tooLarge = true))
                    else -> {
                        picked = Picked(fileName, r.getType(uri) ?: "", bytes)
                        push(Screen.AddFile(fileName, bytes.size.toLong()))
                    }
                }
            }
        }
    }

    /** Save from the file form: add the picked file, or Edit (label and notes only). */
    fun saveFile(id: String?, label: String, notes: String, error: (String) -> Unit) {
        val v = vault ?: return
        val p = picked
        if (id == null && p == null) return error("Not saved")
        io.execute {
            try {
                val saved = if (id != null) v.editFile(v.entry(id) ?: throw IllegalStateException("gone"), label, notes)
                else v.addFile(label, p!!.name, p.mime, p.bytes, notes)
                // The list has it at once (onContents); its detail opens.
                onMain { if (vault === v) { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
            } catch (e: Exception) {
                Log.w(TAG, "save file: ${e::class.java.simpleName}")
                onMain { error("Not saved") }
            }
        }
    }

    /** Open: images, text and PDF inside Vulti; anything else "No preview. Use Export". */
    fun openFile(id: String) {
        val v = vault ?: return
        val e = v.entry(id) ?: return
        val f = e.file ?: return
        if (previewOf(f) == Preview.NONE) { show(Screen.Detail(id, NO_PREVIEW)); return }
        io.execute {
            val p = try { v.readFile(e)?.let { buildPreview(f, it) } } catch (t: Exception) { null }
            onMain {
                val s = screen
                when {
                    vault !== v || s !is Screen.Detail || s.id != id -> p?.close() // locked or moved on meanwhile
                    p == null -> show(Screen.Detail(id, NO_PREVIEW))
                    else -> { preview = p; push(Screen.Preview(id)) }
                }
            }
        }
    }

    /** Export: the system "save as" dialog, prefilled with the file's name. */
    fun exportFile(id: String) {
        val u = ui ?: return
        val f = vault?.entry(id)?.file ?: return
        exportId = id
        inSystemDialog = true
        if (!u.exportFile(f.name, f.mime.ifEmpty { "application/octet-stream" })) { inSystemDialog = false; exportId = null }
    }

    /** Where to write the decrypted copy (null: cancelled). This is the only way a file leaves the app. */
    fun exported(uri: Uri?) {
        inSystemDialog = false
        val id = exportId ?: return
        exportId = null
        val v = vault ?: return
        if (uri == null) return
        io.execute {
            val ok = try {
                val bytes = v.entry(id)?.let { v.readFile(it) } ?: throw IllegalStateException("not here")
                app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IllegalStateException("no stream")
                true
            } catch (e: Exception) {
                Log.w(TAG, "export: ${e::class.java.simpleName}")
                false
            }
            if (!ok) onMain { val s = screen; if (vault === v && s is Screen.Detail && s.id == id) show(Screen.Detail(id, "Not exported")) }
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
        if (vault != null) auto { it.setUnlocked(null) }
        autoLinks.clear()
        vault?.lock()
        quick.locked()
        vault = null
        link = null
        decoyOnly = false
        sharedOnly = false
        withMeOnly = false
        sharedSites = null
        saveToMain = false
        held = emptySet()
        exportId = null
        inSystemDialog = false
        dropPreview()
        picked = null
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
        if (vault != null) { if (!inSystemDialog) lock(); return }
        when (screen) {
            Screen.Scan, is Screen.ShowCode, is Screen.ShareCode, is Screen.ShareAsk -> cancel()
            is Screen.Busy -> if (!runningSetup) cancel() // setup keeps running: the Mac waits for the other phone
            Screen.VaultName, Screen.NoVault, is Screen.Result -> home() // nothing with a vault name stays up
            is Screen.Home -> show(Screen.Home())
            else -> {}
        }
    }

    // ------------------------------------------------------------ locked home

    fun get(site: String) {
        val host = getQuery(site)
        if (host == null) { show(Screen.Home(notFound = site.trim())); return }
        // Refused before the user check: too many lookups lately.
        val wait = quick.waitSeconds()
        if (wait > 0) { show(Screen.Home(note = tooManyTries(wait))); return }
        val u = ui ?: return
        u.authenticate("Get $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                val result = try {
                    quick.find(host)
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

    fun openAddLocked(site: String = "", username: String = "", password: String = "",
                      edit: Boolean = false, totp: Totp? = null, notes: String = "", shared: Boolean = false) {
        stack.clear()
        stack.addLast(Screen.Home())
        show(Screen.AddLocked(site, username, password, edit, totp, notes, shared))
    }

    /**
     * Locked Add: into the main vault's inbox plus this device's quick store.
     * One approval. [toShared]: Add's "Save to" choice on a device with its
     * own vault and shared logins (null: its own vault if it has one). An
     * Edit goes where the login came from.
     */
    fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?,
                   error: (String) -> Unit) {
        val host = siteToHost(site) ?: return error("Not a site")
        if (password.isEmpty()) return error("Password needed")
        val form = screen as? Screen.AddLocked
        val edit = form?.edit == true
        val shared = if (edit) form?.shared == true else (toShared ?: !hasOwnVault())
        // Into the shared logins: the save goes to their owner.
        val owner = if (shared) sharedBy() else null
        val u = ui ?: return
        u.authenticate("Save $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    if (edit) quick.saveLocked(host, username, password, form?.totp, notes, editOf = form?.username, toShared = shared)
                    else quick.saveLocked(host, username, password, notes = notes, toShared = shared)
                    // A member's saves reach the owner with its next scan of the owner's code.
                    val note = if (owner != null) "Saved. Scan $owner's code to send it."
                        else if (edit) "Saved. Approve it at next unlock." else "Saved. Joins the vault at next unlock."
                    try { Reminder.update(app) } catch (_: Exception) {}
                    // The daily reminder needs notifications: asked the first time a locked save waits for this phone's own vault.
                    val ask = owner == null && sharedBy() == null && Reminder.shouldAsk(app)
                    onMain { stack.clear(); show(Screen.Home(note = note)); if (ask) ui?.askNotifications() }
                } catch (e: Exception) {
                    Log.w(TAG, "locked save: ${e::class.java.simpleName}")
                    onMain { error("Not saved") }
                }
            }
        }
    }

    // ------------------------------------------------------- open in app: save

    /**
     * The Add form on screen came from a browser while the decoy vault is
     * unlocked. Save does what it always does (the entry appears in the open
     * list), and the login is also put in the main vault's inbox, because Save
     * never uses the decoy vault and the next real unlock would wipe it there.
     */
    private var saveToMain = false

    /** A browser's save request (from the autofill service): the Add flow, prefilled. */
    fun openSave(site: String, username: String, password: String) {
        when {
            vault != null -> {
                stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Edit(null, site, username, password))
                saveToMain = vault?.isDecoy == true
            }
            hasMain() -> openAddLocked(site, username, password)
            else -> {} // locked saves need a main vault
        }
    }


    // --------------------------------------------------------------- settings

    // What Settings shows about the unlocked vault. All of it is gone at lock.
    val vaultName: String? get() = vault?.slot?.name
    val deviceId: Int? get() = vault?.slot?.state?.deviceId

    /** The vault's devices: name and when each last synced (as recorded in the vault). */
    fun devices(): List<DeviceRow> {
        val v = vault ?: return emptyList()
        val me = deviceId
        val names = v.slot?.state?.names.orEmpty()
        return (1..3).map { id ->
            val seen = v.contents.devices.firstOrNull { it.id.toInt() == id }
            DeviceRow(id, seen?.name ?: names[id] ?: if (id == me) deviceName else "Device $id",
                seen?.syncedAt?.toLong()?.times(1000), id == me)
        }
    }
    /**
     * Delete vault: this vault's slot on this phone only (and what belongs to
     * it as the main vault), together with its decoy vault's slot. The
     * identity key and the quick key stay. Asked for in the decoy vault, where
     * the real vault's slot cannot be found without its name, it removes every
     * vault file on the phone instead; either way the phone then has no vault.
     */
    fun deleteVault() {
        val v = vault ?: return
        val wipe = v.isDecoy
        val slot = v.slot
        val decoySlot = v.decoySlot
        // The vault's last list of blobs: its files go with it. Known only while it is unlocked.
        val blobs = v.contents.blobs
        lock()
        io.execute {
            try { if (wipe) vaults.wipe(slot) else vaults.delete(slot, blobs, decoySlot) } catch (e: Exception) { Log.w(TAG, "delete: ${e::class.java.simpleName}") }
            try { Reminder.update(app) } catch (_: Exception) {}
            auto { it.refresh() }
            hasMainCache = null
            sharedByCache = null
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
