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
import com.vulti.app.ui.ActivityRow
import com.vulti.app.ui.DeviceRow
import com.vulti.app.ui.FilePreview
import com.vulti.app.ui.ImportView
import com.vulti.app.ui.OpenLetter
import com.vulti.app.ui.NO_PREVIEW
import com.vulti.engine.AutoSync
import com.vulti.engine.AutoSyncListener
import com.vulti.engine.ASK_MS
import com.vulti.engine.MemberAsk
import com.vulti.engine.MyAsk
import com.vulti.engine.Emergency
import com.vulti.engine.withoutWww
import com.vulti.engine.NoKeyInPictureException
import com.vulti.engine.Engine
import com.vulti.engine.UnsyncedList
import com.vulti.engine.DropHub
import com.vulti.engine.StaleKeyException
import com.vulti.engine.WrongPassphraseException
import com.vulti.engine.GetThrottle
import com.vulti.engine.Health
import com.vulti.engine.tooManyTries
import com.vulti.engine.Kind
import com.vulti.engine.FileTree
import com.vulti.engine.Preview
import com.vulti.engine.EngineListener
import com.vulti.engine.Link
import com.vulti.engine.Fetching
import com.vulti.engine.Located
import com.vulti.engine.LinkListener
import com.vulti.engine.NotApprovedException
import com.vulti.engine.Outcome
import com.vulti.engine.PhotoClean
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
import com.vulti.engine.siteKey
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.totpFixedValue
import uniffi.vulti_ffi.PasskeyIdentity
import uniffi.vulti_ffi.PasswordHealth
import uniffi.vulti_ffi.KeyShare
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.SecondFactor
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.VaultContents
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.activityLine
import uniffi.vulti_ffi.maxFileSize
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.normalizeVaultName
import java.util.concurrent.Executors

private const val TAG = "Vulti"

sealed class Screen {
    object Scan : Screen()
    /** Unlock, as host: which vault? The typed name lives in the field only. */
    object VaultName : Screen()
    /** Unlock, one-device main vault (SPEC.md 6.27): choose the picture key; the code is the backup. */
    object KeyOpen : Screen()
    /**
     * This phone has neither a vault nor a decoy vault: "No vault on this device".
     * [name]: the name Unlock was given, to create a vault with (APP-UI.md); null: none was typed, Scan only.
     */
    data class NoVault(val name: String? = null) : Screen()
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
    /** Share guest: the picture of taking in shared logins, while it runs and at its end ([line] then). */
    data class Sharing(val progress: com.vulti.engine.ShareProgress, val end: com.vulti.app.ui.ShareEnd = com.vulti.app.ui.ShareEnd.RUNNING,
                       val line: String? = null, val sending: Boolean = false) : Screen()
    /**
     * "<site> 2FA" (SPEC.md 6.23): another device of the vault did a Get of
     * this login and sent its piece of the code. Show code asks for this
     * device's approval, then shows [code], joined from both pieces, in
     * memory only until the screen closes. [failed]: no code to show.
     */
    /** [cvv]: a card's CVV (SPEC.md 6.24): [host] is the card's title, [username] its holder. */
    data class CodeAsk(val host: String, val username: String, val code: Totp? = null, val failed: Boolean = false,
                       val cvv: Boolean = false) : Screen()
    /**
     * A member asks for a shared login's code (SPEC.md 6.30): Send code or
     * Decline. [second]: another device of the vault approved first and sent
     * its piece. [status]: what Send code did ("Code sent to …").
     */
    /** [code]: the code sent from here, shown under "Code sent to <member>." */
    data class MemberAsk(val ask: com.vulti.engine.MemberAsk, val second: Boolean = false, val status: String? = null,
                         val code: com.vulti.engine.GivenCode? = null) : Screen()
    /** Locked home: Scan and Unlock; Get and Add when this phone has a main vault. */
    data class Home(val found: Found? = null, val notFound: String? = null, val note: String? = null) : Screen()
    /**
     * Locked Add, or with [edit] a locked Edit of a found login: username,
     * password and notes can change; [totp] is kept. [shared]: an Edit of a
     * login from the shared logins, which goes to their owner.
     */
    data class AddLocked(val site: String = "", val username: String = "", val password: String = "",
                         val edit: Boolean = false, val totp: Totp? = null, val notes: String = "",
                         val shared: Boolean = false, val loginPage: String = "") : Screen()
    /** Locked Add of a typed item ([kind]: card, identity, wifi, note, ssh): the item form, saved into the main vault's inbox. */
    data class AddItemLocked(val kind: String) : Screen()
    /** A member's Edit of a secure note shared with it ([id]: the note's, from Get): the note form; Save goes to the owner. */
    class EditSharedNote(val id: String, val title: String, val text: String) : Screen()
    /**
     * The locked home's unsynced changes, after their user check: what was
     * saved here and has not joined its vault, and how it syncs. Not a data
     * class: the sites must never be logged.
     */
    class Unsynced(val list: UnsyncedList,
                   /** Instead: the list behind "changes from your other devices" (what changed there, what was used there). */
                   val news: com.vulti.engine.NewsList? = null) : Screen() { override fun toString() = "Unsynced" }
    /**
     * The Inbox, after its user check: what waits for the vault ([list]) and
     * the drops from other devices ([files]) and made here ([sent]).
     */
    class Inbox(val list: UnsyncedList, val files: List<com.vulti.app.ui.InboxFile>, val sent: List<com.vulti.app.ui.InboxSent>,
                /** There is a device to drop to: "Drop clipboard" is offered. */
                val canDrop: Boolean = false) : Screen() {
        override fun toString() = "Inbox"
    }
    /** Files another app shared: Save to vault, or Drop to one of [targets]. [canSave]: none is over the vault's file limit. */
    class Incoming(val names: List<String>, val size: Long, val canSave: Boolean, val targets: List<com.vulti.app.ui.DropTarget>) : Screen() {
        override fun toString() = "Incoming"
    }
    // Unlocked
    object VaultList : Screen()
    /** [note]: one line under a file's buttons ("No preview. Use Export"). */
    data class Detail(val id: String, val note: String? = null) : Screen()
    /**
     * The long list's site page (APP-UI.md "Long lists"): the logins of one
     * site, by username. Not a data class: the site must never be logged.
     */
    class Site(val host: String) : Screen() {
        override fun equals(other: Any?) = other is Site && other.host.equals(host, ignoreCase = true)
        override fun hashCode() = host.lowercase().hashCode()
        override fun toString() = "Site"
    }
    /**
     * id == null: "+" (new entry), with optional prefill; with [kind] a new
     * item of that kind (card, identity, wifi, note, ssh). An existing item is
     * edited by its id alone.
     */
    data class Edit(val id: String?, val site: String = "", val username: String = "", val password: String = "",
                    val totp: Totp? = null, val kind: String? = null, val loginPage: String = "") : Screen()
    /** An otpauth:// setup link: which login the code goes on, or a new one. */
    data class AddCode(val totp: Totp) : Screen()
    /** "+", File, after the picker: the form for the picked file, or only "Too large. 16 MB at most". */
    data class AddFile(val name: String, val size: Long, val tooLarge: Boolean = false) : Screen()
    /** Open: the file shown inside Vulti (Controller.preview). [title]: a file shared with this device, opened from a locked Get (no entry here). */
    data class Preview(val id: String, val title: String? = null) : Screen()
    /** "+", Take Photo: the camera inside Vulti; the photo stays in memory. */
    object Camera : Screen()
    object Pending : Screen()
    object SettingsPage : Screen()
    /** Settings, Sharing: who it is shared with, and what they get (APP-UI.md "Sharing"). */
    object SharingPage : Screen()
    /** The Sharing pane, one kind's list: every entry of [kind] that can be shared, with a switch each. */
    data class SharingKind(val kind: String, val member: String? = null) : Screen()
    /** One member from Sharing's "Shared with": "Same as everyone else", or its own choice. */
    data class SharingMember(val member: String) : Screen()
    /** Password health: flagged logins grouped by issue (unlocked only). */
    object Health : Screen()
    /** Settings, Export emergency key: Passphrase and Repeat passphrase, then Export. */
    object ExportKey : Screen()
    /**
     * The emergency key screen: the key's QR, Save image, Done. The device is
     * locked. Not a data class: the key must never be logged.
     */
    class EmergencyKeyCode(val qr: String) : Screen() { override fun toString() = "EmergencyKeyCode" }
    /** A scanned emergency key: Passphrase, Vault name, Open. Not a data class: the key must never be logged. */
    class OpenKey(val text: String) : Screen() { override fun toString() = "OpenKey" }
    /** Settings, Activity (APP-UI.md "Activity"). */
    object ActivityPage : Screen()
    object BackupPage : Screen()
    /** Settings, About: Docs, Privacy or Terms; [topic] one Docs topic (APP-UI.md "Settings"). */
    data class HelpPage(val kind: com.vulti.engine.HelpPages.Kind, val topic: String? = null) : Screen()
    /** "+", Import Passwords, after the picker: what the CSV holds, then Import (Controller.importSheet). */
    object ImportPage : Screen()
    /** "+", Import Codes: scan Google transfer codes or choose an export, then place each (Controller.codeImport). */
    object CodeImportPage : Screen()
    /**
     * The picture key (SPEC.md 6.18, "The hidden picture key"): first the
     * picture it goes in (Upload a picture, or one from the gallery), then
     * [image], that picture with [key] hidden in it: Choose another picture,
     * Save image, Done. [hiding]: hiding it (seconds); [error]: why the last
     * picture was refused. [png]: [image]'s file, the bytes Save to Files
     * writes (and, made here, the ones sent to the other devices).
     * [madeOn]: the picture came from that device ("The picture on every
     * device"): no [key] here and no Choose another picture.
     */
    class KeyPicture(
        val key: uniffi.vulti_ffi.HiddenPicture?,
        val image: android.graphics.Bitmap? = null,
        val hiding: Boolean = false,
        val error: String? = null,
        val png: ByteArray? = null,
        val madeOn: String? = null,
    ) : Screen() {
        override fun toString() = "KeyPicture"
    }
    /**
     * "Picture key made on <by>" (APP-PROTOCOL.md "The picture on every
     * device"): another device made the picture first, so this one dropped
     * its picture key. Done, or Check key where the run ends with the check.
     * [receiving]: its picture may still come ("Receiving the picture").
     */
    data class PictureMadeOn(val by: String, val receiving: Boolean = false) : Screen()
    /** "No picture was made here" / [hint]: the connection closed before a picture was made here. Done. */
    data class NoPictureHere(val hint: String) : Screen()
    /** A chosen picture that holds a key: Vault name, Open (no passphrase). */
    class OpenPicture(val key: uniffi.vulti_ffi.EmergencyKey) : Screen() { override fun toString() = "OpenPicture" }
    /** Add vault (host): the name, Two devices / Three devices, Create vault. */
    object AddVault : Screen()
    /** Settings, the vault's name, Edit: New name, typed twice, then Rename. */
    object RenameVault : Screen()
    /** Setup with two devices, host and guest: "Make an emergency key", the export form's choice, Make key. */
    object SaveKey : Screen()
    /** One-device setup, after the code and key are checked: Back up your vault. */
    object KeepBackup : Screen()
    /** Opening with a key found no vault here (SPEC.md 6.27): restore it from a backup and the other key. */
    data class RestoreOffer(val error: String? = null) : Screen()
    /** One-device setup, last: Add a second device. */
    object SecondDevice : Screen()
    /** "Check your emergency key": Choose image, Scan; [error] the last check's answer. */
    data class CheckKey(val error: String? = null) : Screen()
    /** The check, a scanned QR code: its passphrase. Not a data class: the key must never be logged. */
    class CheckPassphrase(val text: String) : Screen() { override fun toString() = "CheckPassphrase" }
}

/** What Get was asked for and what it found, each login with its own site. */
data class Found(val site: String, val logins: List<FoundLogin>)

/** What the activity provides: biometrics, and a way to close itself. */
interface Ui {
    /** BiometricPrompt (strong biometric or device credential). done(true) only on success. */
    fun authenticate(title: String, done: (Boolean) -> Unit)
    /** The system file picker (one file); the answer comes back in [Controller.filePicked]. False: none could open. */
    fun pickFile(): Boolean
    /** The system photo picker (several images, no permission); the answer comes back in [Controller.photosPicked]. */
    fun pickPhotos(): Boolean
    /** The system "save as" dialog; the answer comes back in [Controller.exported]. */
    fun exportFile(name: String, mime: String): Boolean
    /** The system's notification permission question (Android 13+), for the daily reminder. */
    fun askNotifications() {}
    /** The system photo picker (one image); the answer comes back in [Controller.picturePicked]. */
    fun pickPicture(): Boolean = false
    /** A haptic the user feels ([Feel]). */
    fun feel(f: Feel) {}
}

/** What the phone lets the user feel: unlocked, paired, found, saved, a code arriving, a copy. */
enum class Feel {
    /** Done: unlocked, paired, found, saved, a code shown. */
    CONFIRM,
    /** Did not work. */
    REJECT,
    /** Needs a look: nothing found, a device asks to join, a code to show. */
    ATTENTION,
    /** A small step: copied, locked, one device joined. */
    TAP,
}

class Controller private constructor(context: Context) {
    val app: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor() // protocol runs (block for a long time)
    private val io = Executors.newSingleThreadExecutor()     // vault edits, quick store, files

    /**
     * The vault's lock running on a thread of its own (it waits for a sync and
     * writes the slot): every protocol run waits for it first, so the next
     * unlock never opens the slot while the last lock is still writing it.
     */
    @Volatile private var locking: Thread? = null
    private fun awaitLock() { try { locking?.join() } catch (_: InterruptedException) {} }
    private fun onWorker(body: () -> Unit) = worker.execute { awaitLock(); body() }
    /** Vault slots are derived with the quick key, so always right after an approval. */
    private val vaults = Vaults(FileStore(app), SlotKey)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Approval lasts a little less than the key's own window, so the app never asks the key outside it. */
    private val throttlePrefs = app.getSharedPreferences("throttle", Context.MODE_PRIVATE)
    val quick = QuickTier(vaults, QuickKey, (DeviceKey.WINDOW_S - 1) * 1000L,
        throttle = GetThrottle(
            load = { throttlePrefs.getString("get", null) },
            save = { throttlePrefs.edit().putString("get", it).commit() },
            clock = { android.os.SystemClock.elapsedRealtime() / 1000.0 }),
        // A device package from automatic sync, and a locked save's unsynced note, are sealed to the quick key's public half.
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

    /**
     * This phone has a tailcat address (the library loaded and its server
     * started once). Set at start, off the main thread (loading the library
     * starts a Go runtime).
     */
    @Volatile private var tailcatReady = false

    init {
        // On every phone, with or without a vault: the decoy slots, and the quick
        // key ahead of the first approval (StrongBox key generation is slow).
        io.execute {
            try { vaults.ensureSlots() } catch (e: Exception) { Log.w(TAG, "slots: ${e::class.java.simpleName}") }
            storeFacts()
            // An earlier member's files go beside a vault of its own.
            try { vaults.moveMembershipAside(); vaultsChanged() } catch (e: Exception) { Log.w(TAG, "member: ${e::class.java.simpleName}") }
            try { QuickKey.ensure() } catch (e: Exception) { Log.w(TAG, "quick key: ${e::class.java.simpleName}") }
            updateReminder()
            // APP-PROTOCOL.md "Over tailcat": the address is learned once (the first start of the
            // server), so that the first code can carry it. Never logged: only whether there is one.
            try {
                val node = vaults.tailcat()
                Log.i(TAG, "tailcat: " + if (node == null) "not loaded" else "loaded")
                if (node != null) kotlin.concurrent.thread(name = "tailcat-check", isDaemon = true) {
                    tailcatReady = node.address(waitMs = 30_000) != null
                    Log.i(TAG, "tailcat: address " + if (tailcatReady) "known" else "none")
                }
            } catch (e: Throwable) { Log.w(TAG, "tailcat: ${e::class.java.simpleName}") }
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
                override fun onFetch(peerName: String, fetch: Link.Fetch?) = data()
                override fun onMoving(peerName: String, moving: Boolean) = syncMoved()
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
        override fun onCodePiece(host: String, username: String, piece: Totp) {
            pieces[host to username] = Piece(piece, System.currentTimeMillis())
            // The home screen or the list turns to it; a form or a QR session is not
            // interrupted: it waits, and shows first when the home screen or the list does.
            onMain {
                val now = screen
                if (now is Screen.Home || now == Screen.VaultList || now is Screen.CodeAsk) {
                    stack.clear(); stack.addLast(base()); show(Screen.CodeAsk(host, username, cvv = piece.fixed))
                }
            }
        }
        // A member's ask for a code (SPEC.md 6.30): first, like the 2FA ask.
        override fun onCodeAsk(ask: MemberAsk) { asksHere[ask.id] = ask; askFirst(ask) }
        override fun onCodeAskPiece(ask: MemberAsk, piece: Totp) { asksHere[ask.id] = ask; askFirst(ask) }
        override fun onCodeAskDone(id: String) {
            asksHere.remove(id); askSent.remove(id)
            // Answered on another device: the ask closes here, also after this device sent its piece.
            // Only the device that sent the code keeps it on screen until Done.
            onMain { val now = screen; if (now is Screen.MemberAsk && now.ask.id == id && now.code == null) home() }
        }
        override fun onCodeAnswer(ask: MyAsk) { onMain { data() } }
        override fun onDeviceSynced(atMs: Long) {
            updateReminder()
            // The host took the inbox, notes and all: the label follows.
            refreshUnsynced()
            data()
        }
        override fun onMemberUpdated(atMs: Long) {
            prefs.edit().putLong("member_updated", atMs).apply()
            updateReminder()
            // The owner took this member's saves.
            refreshUnsynced()
            data()
        }
        override fun onNoLongerShared() {
            vaultsChanged()
            sharedByCache = null
            sharedSites = null
            withMeOnly = false
            prefs.edit().remove("member_updated").apply()
            refreshUnsynced()
            onMain { if (vault == null && screen is Screen.Home) show(Screen.Home()) else data() }
        }
    }

    private val autoSync: AutoSync by lazy {
        AutoSync(KeystoreIdentity.getOrCreate(app), vaults, NsdSyncAdvertiser(app), NsdSyncBrowser(app), deviceName, autoListener,
            deviceKey = QuickKey::publicKey).also { a ->
                a.log = { Log.i(TAG, "auto: $it") }
                com.vulti.engine.SyncTrace.sink = { Log.i(TAG, "sync: $it") }
            }
    }

    private fun auto(body: (AutoSync) -> Unit) = autoExec.execute {
        try { body(autoSync) } catch (e: Exception) { Log.w(TAG, "auto: ${e::class.java.simpleName}") }
    }

    /** A QR session comes first: automatic connections wait while one runs. */
    private fun qrRunning(on: Boolean) = auto { it.paused = on; if (!on) it.refresh() }

    /** The linked device's name and how the link goes ("Linked to <name> by Wi-Fi" / "by tailcat"): the unlock's link or one automatic sync made. */
    fun linkedTo(): String? = (listOfNotNull(link) + autoLinks).firstOrNull { it.linked }?.let { "${it.peerName} by ${it.way}" }

    /** Getting the vault's records from a linked device: the progress bar, with that device's name. */
    fun fetching(): Fetching? = (listOfNotNull(link) + autoLinks).firstNotNullOfOrNull { l ->
        l.fetch?.takeIf { l.linked }?.let { Fetching(it.have, it.total, l.peerName) }
    }

    /**
     * Records or files are going over a link, either way (`Link.moving`): the
     * screen stays on (APP-UI.md "Screen stays on") and auto-lock waits.
     */
    fun syncing(): Boolean = vault != null && (listOfNotNull(link) + autoLinks).any { it.moving }

    /** A link's data started or stopped moving: draw again; once it stops, the idle time counts from then. */
    private fun syncMoved() = onMain { if (!syncing()) touch(); onChange?.invoke(false) }

    /** When the last delta came over any link (ms, 0 = never): "Synced <time>". */
    fun syncedAtMs(): Long = (listOfNotNull(link) + autoLinks).maxOfOrNull { it.syncedAtMs } ?: 0L

    /** A member: when its owner's logins last came (ms, 0 = never), "Updated <time>". */
    fun sharedUpdatedMs(): Long = if (sharedBy() == null) 0L else prefs.getLong("member_updated", 0L)

    /** Settings, "Remind me about unsynced passwords" (this device only). */
    var remindUnsynced: Boolean
        get() = Reminder.enabled(app)
        set(v) {
            Reminder.setEnabled(app, v)
            io.execute { updateReminder() }
        }

    /** [typed] as a vault name (trimmed, lowercased), or null when it is not one. */
    private fun asVaultName(typed: String): String? = try { normalizeVaultName(typed) } catch (e: Exception) { null }

    /** Arms or disarms the daily reminder after the inbox or the setting changed. */
    private fun updateReminder() {
        try { Reminder.update(app) } catch (e: Exception) { Log.w(TAG, "reminder: ${e::class.java.simpleName}") }
    }

    val deviceName: String by lazy {
        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    // ------------------------------------------------------------ navigation

    private fun onMain(body: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) body() else main.post(body)
    }

    private fun show(s: Screen) = onMain { showNow(codeFirst(s)) }

    /**
     * "<site> 2FA" comes before the home screen or the list while a piece
     * that came waits to be shown (SPEC.md 6.23); leaving it (Show code,
     * Done, back) is this device's acknowledgement, and the device that
     * sent the piece stops sending it.
     */
    private fun codeFirst(s: Screen): Screen {
        val was = screen as? Screen.CodeAsk
        if (was != null && !(s is Screen.CodeAsk && s.host == was.host && s.username == was.username)) {
            pieces.remove(was.host to was.username)
            auto { it.codeShown(was.host, was.username) }
        }
        if (s is Screen.CodeAsk && s.code != null) auto { it.codeShown(s.host, s.username) }
        val homeLike = (s is Screen.Home && s.found == null) || s == Screen.VaultList
        if (!homeLike) return s
        val now = System.currentTimeMillis()
        // A member's ask comes first of all (SPEC.md 6.30).
        val waiting = (screen as? Screen.MemberAsk)?.ask?.id
        asksHere.values.filter { now - it.atMs < ASK_MS && it.id != waiting && it.id !in askSent }.minByOrNull { it.atMs }?.let { ask ->
            stack.clear(); stack.addLast(base())
            return Screen.MemberAsk(ask, second = autoSync.askPiece(ask.id) != null)
        }
        val (key, p) = pieces.entries.filter { now - it.value.atMs < PIECE_MS && it.key != (was?.host to was?.username) }
            .maxByOrNull { it.value.atMs }?.toPair() ?: return s
        stack.clear(); stack.addLast(base())
        return Screen.CodeAsk(key.first, key.second, cvv = p.piece.fixed)
    }

    private fun showNow(s: Screen) {
        // A decrypted preview and a picked file live only as long as their screen.
        if (s !is Screen.Preview) dropPreview()
        if (s !is Screen.AddFile) picked = null
        if (s !is Screen.Inbox) inboxTickets = emptyMap()
        if (s !is Screen.Incoming) clearIncoming()
        if (s != Screen.ImportPage) planned = null
        if (s != Screen.CodeImportPage) codeImport = null
        if (s !is Screen.Edit) saveToMain = false
        if ((screen is Screen.EmergencyKeyCode || screen is Screen.KeyPicture) && s !is Screen.EmergencyKeyCode && s !is Screen.KeyPicture) {
            dropKeyImage(); inSystemDialog = false
        }
        (screen as? Screen.OpenPicture)?.let { if (s !is Screen.OpenPicture && s !is Screen.Busy) it.key.destroy() }
        // An export a device did not confirm: its line lasts as long as the key screens.
        if (keyUnconfirmed != null && !inKeyFlow(s)) keyUnconfirmed = null
        // The key screens of a two-device vault: the key's share and the check last as long as they do;
        // so do a picture key's connections.
        if ((keyCheck != null || setupKey != null || alone != null || newKeys != null || restoreRead != null ||
                pictureLink != null || guestCheck != null) && !inKeyFlow(s)) endKeyFlow()
        // An entry's detail opened: it goes to the top of Recent (in memory; written with the next save or at lock),
        // and into the vault for its other devices.
        if (s is Screen.Detail && (screen as? Screen.Detail)?.id != s.id) try {
            vault?.let { v -> v.notePreviousUse(s.id); io.execute { try { v.noteUsed(s.id); v.shareRecent() } catch (e: Exception) {}; recentToQuick(v) } }
        } catch (e: Exception) {}
        felt(screen, s)
        screen = s
        // The join picture lasts to the end of its run's screens.
        if (s is Screen.Home || s == Screen.VaultList || (s is Screen.Result && !s.ok)) join = null
        // Whatever led back to the home screen may have saved, taken in or delivered something.
        if (s is Screen.Home) refreshUnsynced()
        onChange?.invoke(true)
    }

    /** Whether the last screen shown was with the vault open: an unlock and a lock are felt once. */
    private var feltOpen = false

    /** What a change of screen feels like ([Feel]). */
    private fun felt(old: Screen, s: Screen) {
        val open = vault != null
        val f = when {
            open && !feltOpen -> Feel.CONFIRM
            !open && feltOpen -> Feel.TAP
            s == old -> null
            s is Screen.Result -> if (s.ok) Feel.CONFIRM else Feel.REJECT
            s is Screen.Busy && s.done && !(old is Screen.Busy && old.done) -> Feel.CONFIRM
            s is Screen.ShareAsk && old !is Screen.ShareAsk -> Feel.ATTENTION
            s is Screen.MemberAsk && (old as? Screen.MemberAsk)?.ask?.id != s.ask.id -> Feel.ATTENTION
            s is Screen.CodeAsk -> {
                val was = old as? Screen.CodeAsk
                when {
                    was == null || was.host != s.host || was.username != s.username -> Feel.ATTENTION
                    s.code != null && was.code == null -> Feel.CONFIRM
                    s.failed && !was.failed -> Feel.REJECT
                    else -> null
                }
            }
            s is Screen.Home && s.found != null && (old as? Screen.Home)?.found == null -> Feel.CONFIRM
            s is Screen.Home && s.notFound != null && (old as? Screen.Home)?.notFound == null -> Feel.ATTENTION
            s is Screen.Home && s.note?.startsWith("Saved") == true && (old as? Screen.Home)?.note != s.note -> Feel.CONFIRM
            else -> null
        }
        feltOpen = open
        f?.let { ui?.feel(it) }
    }

    private fun dropPreview() {
        preview?.close()
        preview = null
    }

    private fun data() = onMain { onChange?.invoke(false) }

    /** Get, Add, Fill and Save work while locked: a main vault, or logins someone shared with this phone. */
    fun hasMain(): Boolean = hasMainCache ?: (try { vaults.hasMain() || vaults.sharedVault() != null } catch (e: Exception) { false })
        .also { hasMainCache = it }

    /**
     * What the locked home reads about this phone's vaults (each a file read,
     * the main vault's whole file for two of them). The screen reads these at
     * every render, so they are kept here and read again off the main thread
     * whenever the vaults may have changed; the logic keeps its own fresh reads.
     */
    class Facts(val hasMain: Boolean, val hasOwn: Boolean, val noVault: Boolean, val mainOneDevice: Boolean)
    @Volatile private var facts: Facts? = null
    private val factsSeq = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var factsStored = 0L
    private val factsExec = Executors.newSingleThreadExecutor()

    private fun readFacts(): Facts {
        val own = try { vaults.hasMain() } catch (e: Exception) { false }
        return Facts(
            hasMain = own || try { vaults.sharedVault() != null } catch (e: Exception) { false },
            hasOwn = own,
            noVault = try { vaults.hasNoVault() } catch (e: Exception) { false },
            mainOneDevice = try { vaults.mainRoster()?.roster?.size == 1 } catch (e: Exception) { false })
    }

    /** Reads them now (off the main thread) and keeps them unless a later read already landed. */
    private fun storeFacts() {
        val n = factsSeq.incrementAndGet()
        val f = readFacts()
        val changed = synchronized(factsSeq) {
            if (n < factsStored) return
            factsStored = n
            val old = facts
            facts = f
            old == null || old.hasMain != f.hasMain || old.hasOwn != f.hasOwn || old.noVault != f.noVault || old.mainOneDevice != f.mainOneDevice
        }
        if (changed) data()
    }

    /** After a lock still running on its thread, so the read never waits on its writes. */
    private fun refreshFacts() = factsExec.execute { awaitLock(); storeFacts() }

    /** The vaults on this phone may have changed: the caches go, the screen's facts are read again. */
    private fun vaultsChanged() {
        hasMainCache = null
        if (Looper.myLooper() == Looper.getMainLooper()) refreshFacts() else storeFacts()
    }

    /** For the screen: the last facts read; read here only the first time. */
    fun facts(): Facts = facts ?: readFacts().also { f -> synchronized(factsSeq) { if (facts == null) facts = f } }

    /** A vault of this phone's own (not only shared logins). */
    fun hasOwnVault(): Boolean = hasOwnCache ?: (try { vaults.hasMain() } catch (e: Exception) { false })
        .also { if (vault != null) hasOwnCache = it }
    /** [hasOwnVault] while a vault is unlocked: read from disk once per unlock, not at every render. */
    @Volatile private var hasOwnCache: Boolean? = null

    /** Known to hold no vault: the locked home shows only Scan and Add vault. */
    fun hasNoVault(): Boolean = vault == null && try { vaults.hasNoVault() } catch (e: Exception) { false }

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
            // Check key: back from its Scan returns to the check.
            Screen.Scan -> if (checking) show(Screen.CheckKey()) else cancel()
            // Making or checking a two-device vault's key (nothing running): it stays.
            is Screen.Busy -> if (running || !checking) cancel()
            is Screen.ShowCode, is Screen.ShareCode, is Screen.ShareAsk -> cancel()
            // A two-device vault's key screens have no Not now: back stays until the key is checked.
            Screen.SaveKey, is Screen.EmergencyKeyCode, is Screen.KeyPicture, is Screen.PictureMadeOn -> if (keyCheck == null) home()
            is Screen.NoPictureHere -> home()
            Screen.VaultName, is Screen.NoVault, is Screen.Result, is Screen.OpenKey,
            is Screen.OpenPicture, Screen.AddVault, Screen.KeyOpen -> home()
            is Screen.CheckKey -> keyScreen?.let { show(it) } ?: home()
            is Screen.CheckPassphrase -> show(Screen.CheckKey())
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
            Stage.WAITING_FOR_OTHER_PHONE -> Screen.Busy("Paired", "Now scan with your third device", done = true)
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
        override fun onAddingThisPhone() = show(Screen.Busy("Adding this device"))
        override fun onAddQr(step: Int, qr: String) =
            show(Screen.ShowCode(qr, when {
                step == 1 -> "Scan with your other device"
                addingWithKey -> "Scan with the new device" // the first code is skipped
                else -> "Now scan with the new device"
            }))
        override fun onAddWorking() = show(Screen.Busy("Adding the new device"))
        override fun onJoin(progress: com.vulti.engine.JoinProgress) = onMain {
            val was = join
            join = progress
            if (progress.complete && was?.complete != true) ui?.feel(Feel.CONFIRM)
            else if (progress.joined.size > (was?.joined?.size ?: 0)) ui?.feel(Feel.TAP)
            data()
        }
        override fun onQr(qr: String) = show(Screen.ShowCode(qr))
        override fun onEmergencyQr(step: Int, qr: String) =
            show(Screen.ShowCode(qr, if (step == 1) "Scan with your other device" else "Now scan with your third device"))
        override fun onEmergencyWorking() = show(Screen.Busy("Making the emergency key"))
        override fun onRenameQr(step: Int, qr: String) =
            show(Screen.ShowCode(qr, if (step == 1) "Scan with another device" else "Now scan with the third device"))
        override fun onRenameCommitting() = show(Screen.Busy("Renaming vault"))
        override fun onSetupQr(step: Int, devices: Int, qr: String) =
            show(Screen.ShowCode(qr, when {
                devices == 2 -> "Scan with your other device"
                step == 1 -> "Scan with your second device"
                else -> "Scan with your third device"
            }))
        override fun onSetupCreating() = show(Screen.Busy("Creating vault"))
        override fun onMakingKey(hostName: String) {
            // Like Add device, the other devices wait for the third scan: it keeps running in the background.
            runningSetup = true
            show(Screen.Busy("Making an emergency key"))
        }
        override fun onGuestConnected() = show(Screen.Busy("Unlocking"))
        override fun onShareProgress(progress: com.vulti.engine.ShareProgress) {
            shareProgress = progress
            show(Screen.Sharing(progress))
        }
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
        Engine(KeystoreIdentity.getOrCreate(app), vaults, NsdHubFinder(app), NsdAdvertiser(app), deviceName, l,
            quick = quick, deviceKey = QuickKey::publicKey)

    /**
     * A scanned code carries the vault's name. One approval ("Unlock <vault>?",
     * "Add vault <vault>?" or, for the new phone in Add device, "Add this
     * phone to <vault>?") finds the vault for that name (the vault with that
     * name, or for any other name the decoy vault), counts as the quick-tier
     * approval, and is the only question of the whole run.
     */
    fun scanned(text: String) {
        // Check key: the scanned QR is read back, never opened as a vault.
        if (checking && screen == Screen.Scan) { checkScanned(text); return }
        // An emergency key, not a device's code ("Opening with the emergency key").
        if (try { Emergency.isKey(text) } catch (e: Exception) { false }) { stack.clear(); show(Screen.OpenKey(text)); return }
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
            joining -> "Add this device to ${scan.vaultName}?"
            else -> "Unlock ${scan.vaultName}?"
        }
        u.authenticate(question) { ok ->
            if (!ok) { home(); return@authenticate }
            quick.approved()
            // Both wait on the Mac for another phone, so both keep running in the background.
            run(setup || joining, scan.vaultName) { e, at ->
                when {
                    // One vault per phone: a new one only when it has neither a vault nor a decoy vault.
                    setup && !at.isEmpty -> refuse(at, Screen.Result(false, "Already set up"))
                    // Add device on a phone that holds a vault: the engine goes on only if the code is this
                    // very vault's (the phone takes a new key share and keeps its data), which it knows once
                    // the host has sent the vault's key. Any other vault, or the decoy vault, ends there
                    // with the same "Already set up".
                    // Never while a vault is open here: its session would save the old share back.
                    joining && !at.isEmpty && vault != null -> refuse(at, Screen.Result(false, "Already set up"))
                    !setup && !joining && !at.hasVault -> refuse(at, Screen.NoVault())
                    else -> {
                        if (setup) show(Screen.Busy("Finding other device"))
                        if (joining) show(Screen.Busy("Finding your device"))
                        e.answer(scan, at)
                    }
                }
            }
        }
    }

    /** Unlock (host): first the vault's name, on its own screen. */
    fun startUnlock() {
        // A one-device main vault opens with its picture key, chosen on Open with your key;
        // the code is the backup, read by Scan from there (SPEC.md 6.27).
        if (mainOneDevice) { stack.clear(); show(Screen.KeyOpen); return }
        stack.clear(); show(Screen.VaultName)
    }

    /** The main vault is on this device alone (its roster has one device): Unlock scans, and the locked home's lines say "your key". */
    val mainOneDevice: Boolean get() = try { vaults.mainRoster()?.roster?.size == 1 } catch (e: Exception) { false }

    /**
     * Host: the typed name, then biometrics, then the QR, whatever was typed:
     * the vault's name shows the vault's code, any other name the decoy
     * vault's. Only a phone with no vault at all says "No vault on this device".
     */
    fun unlock(typed: String, error: (String) -> Unit) {
        val name = asVaultName(typed) ?: return error("Not a vault name")
        val u = ui ?: return
        u.authenticate("Unlock $name?") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            show(Screen.Busy())
            run(false, name) { e, at ->
                if (!at.hasVault) refuse(at, Screen.NoVault(name)) else e.host(at)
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
        // A two-device vault: Add device brings in a third device (or, with the key, the lost one back).
        val two = twoDevices
        val one = oneDevice
        val u = ui ?: return
        u.authenticate("Add a device") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            // Opened with the emergency key: the key's share is the second participant ("Add device with the emergency key").
            val key = emergency
            emergency = null
            lock()
            addingWithKey = key != null
            addingToTwo = two
            addingToOne = one
            show(Screen.Busy())
            run(true, name) { e, at ->
                try {
                    when {
                        !at.hasVault -> refuse(at, Screen.NoVault())
                        key != null -> e.addDeviceWithKey(at, key)
                        else -> e.addDevice(at)
                    }
                } finally { key?.destroy() }
            }
        }
    }

    // ------------------------------------------------------ emergency key

    /** Opened with the emergency key: its share, in memory until the vault locks. */
    private var emergency: KeyShare? = null
    /** The Add device running now is the one with the emergency key. */
    @Volatile private var addingWithKey = false

    /** The vault was opened with the emergency key: the list's line and its Add device. */
    val openedWithKey: Boolean get() = emergency != null

    /** Shortest passphrase Export accepts. */
    val minPassphrase: Int get() = try { Emergency.minPassphrase } catch (e: Exception) { 8 }

    /** Settings, Export emergency key: the form. */
    fun openExportKey() = push(Screen.ExportKey)

    /** The form's Export is enabled: long enough, both fields the same. */
    private fun passphraseReady(passphrase: String, repeat: String): Boolean =
        passphrase == repeat && passphrase.trim().let { it.codePointCount(0, it.length) } >= minPassphrase

    /**
     * Export: biometrics, then both other devices scan this one's codes in
     * turn. The vault locks first (its key share is about to change) and is
     * found again under its name, under the approval. The key is shown once,
     * on its own screen.
     */
    fun exportKey(passphrase: String, repeat: String, error: (String) -> Unit) {
        val v = vault ?: return
        val name = v.slot.name
        if (!passphraseReady(passphrase, repeat)) return
        // As the core compares them: the QR must never be a way to test vault names.
        val same = asVaultName(passphrase) == name
        if (same) return error("Use something other than the vault's name")
        val u = ui ?: return
        u.authenticate("Export emergency key") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            lock()
            show(Screen.Busy())
            run(true, name) { e, at ->
                if (!at.hasVault) refuse(at, Screen.NoVault()) else e.exportEmergencyKey(at, passphrase)
            }
        }
    }

    /** The same export, as a picture: no passphrase. */
    fun exportPicture() {
        val v = vault ?: return
        val name = v.slot.name
        val u = ui ?: return
        u.authenticate("Export emergency key") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            lock()
            show(Screen.Busy())
            run(true, name) { e, at ->
                if (!at.hasVault) refuse(at, Screen.NoVault()) else e.exportEmergencyKey(at, null)
            }
        }
    }

    // -------------------------------------------- two-device vaults (SPEC 6.21)

    /** The Add device running now is on a two-device vault (for its result line). */
    @Volatile private var addingToTwo = false
    /** The Add device running now is on a one-device vault (for its result line). */
    @Volatile private var addingToOne = false

    /** One-device setup (SPEC.md 6.27): the QR code, the picture key, then a check of each. */
    enum class OneStep { QR, PICTURE, CHECK_QR, CHECK_PICTURE, RESTORE_QR, RESTORE_PICTURE }
    /** One-device setup: the vault made but not saved, until the code and the key are checked. */
    private var alone: com.vulti.engine.AloneSetup? = null
    /** One-device setup: which key screen is on. */
    var oneStep: OneStep? = null
        private set

    /** Make a new code and key (one-device vault): the new share and keys, in memory until both are checked. */
    private var newKeys: com.vulti.engine.NewKeys? = null

    /** On a key screen that ends with a check: a two-device vault's, a one-device setup, or Make a new code and key. */
    private val checking: Boolean get() = keyCheck != null || alone != null || newKeys != null || restoreRead?.head != null

    /** The unlocked vault is on this device alone, with a code and a key. */
    val oneDevice: Boolean get() {
        val share = vault?.slot?.state?.share ?: return false
        // Read at every render: the share is parsed once per change of the vault's state.
        oneDeviceMemo?.let { (s, one) -> if (s === share) return one }
        val one = try { KeyShare.fromBytes(share).isOneDevice() } catch (e: Exception) { false }
        oneDeviceMemo = share to one
        return one
    }
    @Volatile private var oneDeviceMemo: Pair<ByteArray, Boolean>? = null
    /** Setup with two devices (host and guest): the key's share, in memory until the key screens end or the vault locks. */
    private var setupKey: KeyShare? = null
    /** The check that ends the key screens of a two-device vault; null otherwise. */
    private var keyCheck: com.vulti.engine.KeyCheck? = null
    /** The key screen the check came from (its kind: picture or QR). */
    private var keyScreen: Screen? = null
    /**
     * Export emergency key, host: the line for the device (or two) that did not say it saved
     * its new key share ([Outcome.EmergencyKeyMade.unconfirmedLine]); null: every device did.
     * The key screens show the key as usual, with this line under their title.
     */
    var keyUnconfirmed: String? = null
        private set

    // The picture on every device (APP-PROTOCOL.md): the picture key lives
    // only while the run's connections are open and the key screens are up.
    /**
     * The run's connections, kept open through the key screens, and the
     * picture key while it lives here ([com.vulti.engine.PictureLink.picture]);
     * null when there are none. Kept (closed) after its connection closes,
     * until the key screens end.
     */
    private var pictureLink: com.vulti.engine.PictureLink? = null
    /** Export guest of a two-device vault: the check its run ends with, once the picture is made here. */
    private var guestCheck: com.vulti.engine.KeyCheck? = null

    /** Setup's form choice offers the picture: this device holds the picture key. */
    val pictureOffered: Boolean get() = pictureLink?.picture != null

    /** The key screens end with Check key instead of Done. */
    val checkingKey: Boolean get() = checking

    /** The key being checked is a picture (else a QR): the check offers its way first. */
    val checkingPicture: Boolean get() = oneStep?.let { it == OneStep.CHECK_PICTURE || it == OneStep.RESTORE_PICTURE }
        ?: (keyScreen is Screen.KeyPicture || keyScreen is Screen.PictureMadeOn)

    /** The unlocked vault is a two-device vault (its devices, as an export counts them). */
    val twoDevices: Boolean get() = try { vault?.slot?.state?.devices()?.size == 2 } catch (e: Exception) { false }

    /**
     * The list's top line: the emergency key made at this share's epoch was
     * never checked. Only the real vault keeps the flag.
     */
    val keyNotSaved: Boolean get() = emergency == null && try {
        vault?.let { !it.isDecoy && it.slot.state?.keyNotChecked() == true } == true
    } catch (e: Exception) { false }

    private fun inKeyFlow(s: Screen) = s == Screen.SaveKey || s is Screen.EmergencyKeyCode || s is Screen.KeyPicture || s is Screen.PictureMadeOn ||
        s is Screen.CheckKey || s is Screen.CheckPassphrase || s == Screen.Scan || s is Screen.Busy || s is Screen.RestoreOffer

    private fun endKeyFlow() {
        keyCheck?.close(); keyCheck = null
        // A one-device vault whose keys were not both checked was never saved: nothing is left.
        val a = alone
        if (a != null) { setupKey = null; alone = null; a.discard() }
        // Make a new code and key not finished: the old code and key still open the vault.
        newKeys?.let { newKeys = null; it.discard() }
        // Restore on a new device left before its code and key were checked: nothing was saved.
        restoreRead?.let { restoreRead = null; it.first.destroy() }
        restoreFile = null
        oneStep = null
        setupKey?.destroy(); setupKey = null
        keyScreen = null
        // The picture key goes, and its connections close, with the key screens (after what is being sent).
        pictureLink?.close(); pictureLink = null
        guestCheck?.close(); guestCheck = null
    }

    /** The key screens begin with [link] (a picture key's connections): what comes over it is handled on main. */
    private fun startPictureLink(link: com.vulti.engine.PictureLink?) {
        pictureLink = link ?: return
        link.start(object : com.vulti.engine.PictureLink.Listener {
            override fun onPictureMade(by: String, dropped: Boolean) = onMain { if (pictureLink === link) pictureMadeElsewhere(by, dropped) }
            override fun onKeyChecked(by: String) = onMain { if (pictureLink === link) keyCheckedElsewhere(by) }
            override fun onClosed() = onMain { if (pictureLink === link) pictureLinkClosed(link) }
            override fun onPicture(by: String, n: Int, png: ByteArray, pixels: com.vulti.engine.PictureLink.Pixels) {
                // Off main: the picture as a Bitmap, then shown on main.
                val bmp = try { com.vulti.app.PictureCodec.bitmap(pixels.rgba, pixels.width, pixels.height) } catch (e: Exception) { return }
                onMain { if (pictureLink === link) pictureArrived(by, png, bmp) }
            }
        }) { png -> com.vulti.app.PictureCodec.rgba(png)?.let { com.vulti.engine.PictureLink.Pixels(it.rgba, it.width, it.height) } }
    }

    /** "Picture key made on <by>", with "Receiving the picture" while it may still come over [link]. */
    private fun madeOnScreen(by: String, link: com.vulti.engine.PictureLink?) =
        Screen.PictureMadeOn(by, receiving = link != null && link.isOpen && !link.made)

    /**
     * The picture [by] made, whole and checked against this device's picture
     * key (APP-PROTOCOL.md "The picture on every device"): shown as this
     * device's key screen, "Made on <by>", in place of "Picture key made on
     * <by>" or of an earlier one from it. In memory only, gone with the key
     * screens. Under the check, it becomes the screen the check goes back to.
     */
    private fun pictureArrived(by: String, png: ByteArray, image: android.graphics.Bitmap) {
        val shown = Screen.KeyPicture(null, image, png = png, madeOn = by)
        val s = screen
        fun here(k: Screen?) = (k is Screen.PictureMadeOn && k.by == by) || (k is Screen.KeyPicture && k.madeOn == by)
        when {
            here(s) -> { stack.clear(); show(shown) }
            (s is Screen.CheckKey || s is Screen.CheckPassphrase || s == Screen.Scan || s is Screen.Busy) && here(keyScreen) -> keyScreen = shown
        }
    }

    /**
     * `picture_made` from [by]: with no picture made or being hidden here,
     * the link has dropped this device's picture key ([dropped]); it leaves
     * the picture choice (in setup the form choice too) for "Picture key made
     * on <by>". One that made a picture, or is hiding one, keeps it.
     */
    private fun pictureMadeElsewhere(by: String, dropped: Boolean) {
        if (!dropped) return
        val s = screen
        if ((s is Screen.KeyPicture && s.image == null && !s.hiding) || s == Screen.SaveKey) { stack.clear(); show(madeOnScreen(by, pictureLink)) }
    }

    /**
     * `key_checked` from [by]: a device that keeps the "key not checked" flag
     * clears it, and while its key screens are up shows the check's tick.
     */
    private fun keyCheckedElsewhere(by: String) {
        val check = keyCheck ?: guestCheck
        val tick = {
            if (inKeyFlow(screen) && (keyCheck ?: guestCheck) === check) {
                stack.clear(); show(Screen.Result(true, "Emergency key checked", "Checked on $by"))
            }
        }
        if (check == null) { tick(); return }
        io.execute {
            try { check.savedElsewhere() } catch (e: Exception) { Log.w(TAG, "checked elsewhere: ${e::class.java.simpleName}") }
            onMain { tick() }
        }
    }

    /**
     * A guest's connection closed: the picture key goes. Showing the picture
     * choice with no picture made: "No picture was made here".
     */
    private fun pictureLinkClosed(link: com.vulti.engine.PictureLink) {
        link.close()
        val s = screen
        if (s is Screen.KeyPicture && s.image == null && !s.hiding && !link.made) { stack.clear(); show(Screen.NoPictureHere(link.noPictureLine)) }
        // No picture came before the connection closed: "Picture key made on <by>" stays, with nothing more to wait for.
        if (s is Screen.PictureMadeOn && s.receiving) { stack.clear(); show(Screen.PictureMadeOn(s.by)) }
        (keyScreen as? Screen.PictureMadeOn)?.let { if (it.receiving) keyScreen = Screen.PictureMadeOn(it.by) }
    }

    /** The picture key was dropped here: no new picture from it. */
    private val pictureDropped: Boolean get() = pictureLink?.dropped == true

    /** Settings, the vault's name, Edit. */
    fun openRenameVault() { if (vault != null) push(Screen.RenameVault) }

    /**
     * Rename vault (APP-UI.md "Settings"): biometrics, then every other device
     * scans this one's codes in turn, and all of them move the vault to the
     * new name. The vault locks first and is found again under its name,
     * under the approval; this device stays locked after.
     */
    fun renameVault(typed: String, again: String, error: (String) -> Unit) {
        val v = vault ?: return
        val name = v.slot.name
        val newName = asVaultName(typed) ?: return error("Not a vault name")
        if (asVaultName(again) != newName) return error("Names don't match")
        val u = ui ?: return
        val one = oneDevice
        u.authenticate("Rename vault") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            lock()
            show(Screen.Busy())
            // The host waits for the other devices: it keeps running in the background.
            run(!one, name) { e, at ->
                when {
                    !at.hasVault -> refuse(at, Screen.NoVault())
                    // One device: nothing to wait for; the vault moves here.
                    one -> e.renameAlone(at, newName)
                    else -> e.renameVault(at, newName)
                }
            }
        }
    }

    /** Locked home, Add vault: the name and the choice. */
    fun openAddVault() { stack.clear(); show(Screen.AddVault) }

    /**
     * Create vault: one approval ("Add vault <name>?"), then this device
     * hosts the setup (id 1) and shows the code(s). [devices] 2 or 3; 1:
     * made here, then the key screens, saved only once the code and the key are checked.
     */
    fun addVault(typed: String, devices: Int, error: (String) -> Unit) {
        val name = asVaultName(typed) ?: return error("Not a vault name")
        val u = ui ?: return
        u.authenticate("Add vault $name?") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            show(Screen.Busy())
            // The host waits for the other devices: it keeps running in the background.
            run(true, name) { e, at ->
                when {
                    !at.isEmpty -> refuse(at, Screen.Result(false, "Already set up"))
                    devices == 1 -> try { Outcome.AlonePrepared(e.prepareAlone(at)) } catch (t: Throwable) { at.close(); throw t }
                    else -> e.hostSetup(at, devices)
                }
            }
        }
    }

    /** Save your emergency key, Make key: the picture, or a QR under [passphrase]. */
    fun makeKey(picture: Boolean, passphrase: String, repeat: String, error: (String) -> Unit) {
        val nk = newKeys
        val key = setupKey
        if (key == null && nk == null) return
        val name = vault?.slot?.name ?: keyCheck?.vaultName ?: alone?.vaultName ?: nk?.vaultName ?: return
        // One device: share 4 is always the QR code.
        if ((alone != null || nk != null) && picture) return
        // Two devices: the picture key the setup made, its picture chosen next (an older host makes none).
        if (picture) {
            // Setup with two devices: the picture key the setup made (the devices keep the key's share sealed
            // under it), while it lives here; none from an older host.
            val p = pictureLink?.picture ?: return
            stack.clear()
            show(Screen.KeyPicture(p))
            return
        }
        if (!passphraseReady(passphrase, repeat)) return
        if (asVaultName(passphrase) == name) return error("Use something other than the vault's name")
        show(Screen.Busy())
        val a = alone
        io.execute {
            val made: String? = try {
                when {
                    nk != null -> nk.qr(passphrase, name)
                    // One device: the code holds share 5 sealed under the picture key too.
                    a != null -> a.qr(passphrase, name)
                    else -> uniffi.vulti_ffi.sealEmergencyKey(key!!, passphrase, name)
                }
            } catch (e: Exception) { null }
            onMain {
                when {
                    screen !is Screen.Busy || setupKey !== key || newKeys !== nk -> {}
                    made != null -> { show(Screen.EmergencyKeyCode(made)) }
                    else -> show(Screen.Result(false, "Could not make the key"))
                }
            }
        }
    }

    /**
     * Save your emergency key, "Saved on my other device": this device clears
     * its "key not checked" flag, as a passed check does, and goes back to
     * the resting screen (the unlocked vault, on either device).
     */
    fun savedOnOtherDevice() {
        val check = keyCheck ?: return
        if (screen != Screen.SaveKey || setupKey == null) return
        show(Screen.Busy())
        io.execute {
            try { check.savedElsewhere() } catch (e: Exception) { Log.w(TAG, "saved elsewhere: ${e::class.java.simpleName}") }
            onMain { if (keyCheck === check && screen is Screen.Busy) home() }
        }
    }

    /** Check key, on the key screen. */
    fun checkKey() {
        val s = screen
        // "Picture key made on <device>": the check reads the saved picture back, with no picture key here.
        if (!checking || (s !is Screen.EmergencyKeyCode && s !is Screen.KeyPicture && s !is Screen.PictureMadeOn)) return
        if (s is Screen.KeyPicture && s.image == null) return
        keyScreen = s
        if (alone != null || newKeys != null) oneStep = OneStep.CHECK_QR
        show(Screen.CheckKey())
    }

    /** One-device setup, Next on the QR code: the picture key (share 5). */
    fun nextKey() {
        val a = alone
        val nk = newKeys
        if (a == null && nk == null) return
        if (oneStep != OneStep.QR || screen !is Screen.EmergencyKeyCode) return
        val picture = a?.picture ?: nk!!.picture
        oneStep = OneStep.PICTURE
        stack.clear()
        show(Screen.KeyPicture(picture))
    }

    /** Scan, on the check screen: a printed QR. */
    fun checkScan() { if (checking) show(Screen.Scan) }

    /** Choose image, on the check screen. */
    fun checkChoosePicture() {
        val u = ui ?: return
        if (!checking) return
        inSystemDialog = true
        if (!u.pickPicture()) inSystemDialog = false
    }

    private fun checkScanned(text: String) {
        val isKey = try { Emergency.isKey(text) } catch (e: Exception) { false }
        show(if (isKey) Screen.CheckPassphrase(text.trim()) else Screen.CheckKey(NoKeyInPictureException().message))
    }

    private fun checkPicture(bytes: ByteArray?) {
        inSystemDialog = false
        if (bytes == null) return
        show(Screen.Busy())
        io.execute {
            val px = com.vulti.app.PictureCodec.rgba(bytes)
            // The QR's saved image: its text, then its passphrase.
            val qr = px?.let { com.vulti.app.PictureCodec.qrText(it) }?.takeIf { try { Emergency.isKey(it) } catch (e: Exception) { false } }
            if (qr != null) { onMain { show(Screen.CheckPassphrase(qr.trim())) }; return@execute }
            val key = try { px?.let { Emergency.openPicture(it.rgba, it.width, it.height) } } catch (e: Exception) { null }
            if (key == null) onMain { show(Screen.CheckKey(NoKeyInPictureException().message)) } else runCheck(key, picture = true)
        }
    }

    /** The check's passphrase screen, Check. */
    fun checkPassphrase(text: String, passphrase: String) {
        if (!checking) return
        show(Screen.Busy())
        io.execute {
            val key = try { Emergency.open(text, passphrase) } catch (e: Exception) { null }
            if (key == null) onMain { show(Screen.CheckKey("Wrong passphrase")) } else runCheck(key, picture = false)
        }
    }

    /** On [io]: the key read back must open the vault with this device's share; a pass clears the flag. */
    private fun runCheck(key: uniffi.vulti_ffi.EmergencyKey, picture: Boolean) {
        restoreRead?.let { if (it.head != null) { restoreWith(it, key, picture); return } }
        alone?.let { runOneCheck(it, key); return }
        newKeys?.let { runNewKeysCheck(it, key, picture); return }
        val check = keyCheck
        val line = try {
            check?.check(key) ?: throw com.vulti.engine.NotThisVaultKeyException()
            null
        } catch (e: com.vulti.engine.NotThisVaultKeyException) {
            e.message
        } catch (e: Exception) {
            com.vulti.engine.NotThisVaultKeyException().message
        } finally { key.destroy() }
        onMain {
            if (keyCheck !== check || screen !is Screen.Busy) return@onMain
            if (line != null) show(Screen.CheckKey(line))
            else {
                // A picture key's check passed: the other devices are told ("key_checked") before the connections close.
                if (picture) pictureLink?.keyChecked()
                stack.clear(); show(Screen.Result(true, "Emergency key checked", "Your vault is ready"))
            }
        }
    }

    /**
     * On [io], one-device setup: the key read back must be the one asked for
     * (the QR code, then the picture key). After both, the vault is saved and
     * opens here with the QR code's share held (Add device needs a key), then
     * Back up your vault.
     */
    private fun runOneCheck(a: com.vulti.engine.AloneSetup, key: uniffi.vulti_ffi.EmergencyKey) {
        val step = oneStep
        val id = try { a.keyId(key) } catch (e: Exception) { null } finally { key.destroy() }
        val picture = id == com.vulti.engine.SPARE_ID
        val line = when {
            id == null -> com.vulti.engine.NotThisVaultKeyException().message
            picture && step == OneStep.CHECK_QR -> "That's your picture key. Check your QR code here."
            !picture && step == OneStep.CHECK_PICTURE -> "That's your QR code. Check your picture key here."
            else -> null
        }
        if (line != null || !picture) {
            onMain {
                if (alone !== a || screen !is Screen.Busy) return@onMain
                if (line == null) oneStep = OneStep.CHECK_PICTURE
                show(Screen.CheckKey(line))
            }
            return
        }
        val session = try { com.vulti.engine.OneDevice.commit(vaults, a) } catch (e: Exception) {
            Log.w(TAG, "one device: ${e::class.java.simpleName}"); null
        }
        onMain {
            if (alone !== a) return@onMain
            // Saved: the key screens end without discarding it; the QR code's share stays as the open vault's key.
            alone = null; setupKey = null; oneStep = null; keyScreen = null
            if (session == null) { a.qrKey.destroy(); show(Screen.Result(false, "Could not save the vault")); return@onMain }
            stack.clear()
            adopt(session, null)
            emergency = a.qrKey
            // Restore on a new device: the backup's files, then the list.
            val restored = restoreFile
            restoreFile = null
            when {
                !foreground -> lock()
                restored != null -> { home(); if (restored.second > 0) restoreFrom(restored.first) }
                else -> show(Screen.KeepBackup)
            }
        }
    }

    /**
     * Settings, Make a new code and key (one-device vault; APP-UI.md "Settings"): this
     * device and the key the vault was opened with make a new code and key, here.
     * The vault locks first (its open copy would save the old share over the
     * new one) and is found again under its name, under the approval. The new
     * share is saved only once the new code and key are checked.
     */
    fun makeNewKeys() {
        val v = vault ?: return
        val held = emergency ?: return
        if (!oneDevice) return
        val name = v.slot.name
        val u = ui ?: return
        u.authenticate("Make a new code and key") { ok ->
            if (!ok || vault !== v) return@authenticate
            quick.approved()
            // A copy: the vault's lock destroys the share it was opened with.
            val key = try { KeyShare.fromBytes(held.toBytes()) } catch (e: Exception) { return@authenticate }
            lock()
            show(Screen.Busy())
            run(false, name) { _, at ->
                try {
                    if (!at.hasVault) refuse(at, Screen.NoVault())
                    else try { Outcome.NewKeysMade(com.vulti.engine.OneDevice.newKeys(at, key)) } catch (t: Throwable) { at.close(); throw t }
                } finally { key.destroy() }
            }
        }
    }

    /**
     * On [io], Make a new code and key: the key read back must be a new one, of the kind
     * asked for, told by how it was read (a picture, or a QR), as in the decoy
     * vault too. After both, the new share is saved and the old code and key stop working.
     */
    private fun runNewKeysCheck(nk: com.vulti.engine.NewKeys, key: uniffi.vulti_ffi.EmergencyKey, picture: Boolean) {
        val step = oneStep
        val ok = try { nk.check(key); true } catch (e: Exception) { false } finally { key.destroy() }
        val line = when {
            !ok -> com.vulti.engine.NotThisVaultKeyException().message
            picture && step == OneStep.CHECK_QR -> "That's your picture key. Check your QR code here."
            !picture && step == OneStep.CHECK_PICTURE -> "That's your QR code. Check your picture key here."
            else -> null
        }
        if (line != null || !picture) {
            onMain {
                if (newKeys !== nk || screen !is Screen.Busy) return@onMain
                if (line == null) oneStep = OneStep.CHECK_PICTURE
                show(Screen.CheckKey(line))
            }
            return
        }
        var reopened: Outcome.Recovered? = null
        val saved = try { reopened = com.vulti.engine.OneDevice.commitNewKeys(vaults, nk); true } catch (e: Exception) {
            Log.w(TAG, "new keys: ${e::class.java.simpleName}"); false
        }
        onMain {
            if (newKeys !== nk) { reopened?.let { it.vault.lock(); it.emergency.destroy() }; return@onMain }
            newKeys = null; oneStep = null; keyScreen = null
            stack.clear()
            // Opened again with the new code's share (APP-PROTOCOL.md "Ending unlocked"): back to the list.
            reopened?.let { r ->
                emergency = r.emergency
                adopt(r.vault, null)
                if (!foreground) lock()
                return@onMain
            }
            show(if (saved) Screen.Result(true, "New code and key checked", "Your old code and key no longer open the vault")
                 else Screen.Result(false, "Could not save the new keys"))
        }
    }

    // ------------------------------------------- backup reminder (SPEC.md 6.27, "Reminders")

    /** Not now on the backup line: hidden until the next unlock. */
    private var backupLater = false

    /**
     * The list's top line, one-device vaults only (never with the key line):
     * the vault changed since its last backup, which is 7 days old or more, or there is none.
     */
    val backupDue: Boolean get() = !backupLater && oneDevice && !keyNotSaved && try {
        vault?.let { v ->
            // Read at every render: the walk over the entries is made once per change (and minute).
            val mark = v.slot.state?.backup
            val entries = v.contents.entries
            val now = System.currentTimeMillis() / 1000
            backupDueMemo?.takeIf { it.mark == mark && it.entries === entries && it.minute == now / 60 }?.due
                ?: com.vulti.engine.BackupMark.due(mark, entries, now).also { backupDueMemo = BackupDueMemo(mark, entries, now / 60, it) }
        } == true
    } catch (e: Exception) { false }
    private class BackupDueMemo(val mark: com.vulti.engine.BackupMark?, val entries: List<uniffi.vulti_ffi.Entry>, val minute: Long, val due: Boolean)
    @Volatile private var backupDueMemo: BackupDueMemo? = null

    /** When the open vault's last backup was saved (unix seconds); null: none. */
    val lastBackupAt: Long? get() = try { vault?.slot?.state?.backup?.at } catch (e: Exception) { null }

    /** The backup line, Not now. */
    fun backupNotNow() { backupLater = true; data() }

    // ------------------------------------- restore on a new device (SPEC.md 6.27)

    /** Restore on a new device: what is known before the vault opens. [first]: the key the name was typed for. */
    private class RestoreRead(val name: String, val first: uniffi.vulti_ffi.EmergencyKey, val firstPicture: Boolean) {
        var uri: Uri? = null
        var head: ByteArray? = null
    }
    private var restoreRead: RestoreRead? = null
    /** The picker is up for No vault here, Choose backup. */
    private var restoreChoosing = false
    /** Restore on a new device, until the vault opens: the backup (its files follow) and how many files it holds. */
    private var restoreFile: Pair<Uri, Int>? = null

    /** On the worker: opening with [key] found no vault for [name] here. It is kept for the restore. */
    private fun offerRestore(at: Located, name: String, key: uniffi.vulti_ffi.EmergencyKey, picture: Boolean): Outcome? {
        at.close()
        onMain {
            restoreRead?.first?.destroy()
            restoreRead = RestoreRead(name, key, picture)
            stack.clear()
            show(Screen.RestoreOffer())
        }
        return null
    }

    /** No vault here, Choose backup: the system picker. */
    fun restoreChooseBackup() {
        val u = ui ?: return
        if (restoreRead == null || screen !is Screen.RestoreOffer) return
        restoreChoosing = true
        inSystemDialog = true
        if (!u.pickFile()) { inSystemDialog = false; restoreChoosing = false }
    }

    /** No vault here, or reading the other key: Cancel. */
    fun cancelRestore() = home()

    /** The backup chosen: its head is read and kept; then the other key, on the check screens. */
    private fun restoreBackupChosen(uri: Uri) {
        val r = restoreRead ?: return
        show(Screen.Busy())
        io.execute {
            val result = try {
                app.contentResolver.openInputStream(uri)?.use { com.vulti.engine.RestoreOnNewDevice.head(it.buffered()) }
                    ?: throw IllegalStateException("no stream")
            } catch (e: Exception) { e }
            onMain {
                if (restoreRead !== r) return@onMain
                if (result !is ByteArray) {
                    show(Screen.RestoreOffer(com.vulti.engine.RestoreOnNewDevice.describe(result as Throwable)))
                    return@onMain
                }
                r.uri = uri
                r.head = result
                oneStep = if (r.firstPicture) OneStep.RESTORE_QR else OneStep.RESTORE_PICTURE
                show(Screen.CheckKey())
            }
        }
    }

    /**
     * On [io], the other key read: "Restore <vault>?", then the vault opens
     * from the backup and the code and the key and is reshared to a new code and key, all in
     * memory. The one-device setup's key screens follow; it is saved only once
     * the new code and key are checked. A refusal goes back to the other key, saying why.
     */
    private fun restoreWith(r: RestoreRead, key: uniffi.vulti_ffi.EmergencyKey, picture: Boolean) {
        if (picture == r.firstPicture) {
            key.destroy()
            onMain {
                if (restoreRead === r) show(Screen.CheckKey(if (picture) "That's the same key. Use your QR code" else "That's the same code. Use your picture key"))
            }
            return
        }
        val head = r.head ?: run { key.destroy(); return }
        onMain {
            val u = ui
            if (restoreRead !== r || u == null) { key.destroy(); return@onMain }
            u.authenticate("Restore ${r.name}?") { ok ->
                if (!ok || restoreRead !== r) { key.destroy(); if (restoreRead === r) show(Screen.CheckKey()); return@authenticate }
                quick.approved()
                show(Screen.Busy("Restoring"))
                run(false, r.name) { e, at ->
                    try {
                        Outcome.RestorePrepared(e.prepareRestore(head, r.first, key, at))
                    } catch (t: Exception) {
                        at.close()
                        Log.w(TAG, "restore: ${t::class.java.simpleName}")
                        val line = if (t is com.vulti.engine.ProtocolException && t.message == "already set up") "A vault with this name is already on this device"
                            else com.vulti.engine.RestoreOnNewDevice.describe(t)
                        onMain { if (restoreRead === r) show(Screen.CheckKey(line)) }
                        null
                    } finally { key.destroy() }
                }
            }
        }
    }

    /** One-device setup, Not now on Back up your vault (or after saving one). */
    fun backupStepDone() { if (screen == Screen.KeepBackup) show(Screen.SecondDevice) }

    /** The long side a gallery picture is made at for the key; `hide` keeps it. */
    private val gallerySide = 2048

    /** Choose another picture, on the picture key's screen: the same key, back to the choice. */
    fun anotherPicture() {
        val s = screen as? Screen.KeyPicture ?: return
        // The picture key was dropped (its connection closed), or the picture came from another device: it stays, no other.
        if (s.hiding || pictureDropped || s.madeOn != null) return
        show(Screen.KeyPicture(s.key ?: return))
    }

    /** Upload a picture, on the picture key's screen: the system photo picker. */
    fun uploadKeyPicture() {
        val s = screen as? Screen.KeyPicture ?: return
        if (s.image != null || s.hiding || pictureDropped || s.key == null) return
        val u = ui ?: return
        inSystemDialog = true
        if (!u.pickPicture()) inSystemDialog = false
    }

    /** Gallery picture [index], on the picture key's screen. */
    fun galleryKeyPicture(index: Int) {
        val h = gallerySide * 3 / 4
        hideKey { Emergency.galleryPicture(index, gallerySide, h).let { com.vulti.app.PictureCodec.Pixels(it, gallerySide, h) } }
    }

    /** The uploaded picture's file, read as for any picked image. */
    private fun hideKeyInUploaded(bytes: ByteArray?) {
        inSystemDialog = false
        if (bytes == null) return
        hideKey { com.vulti.app.PictureCodec.rgba(bytes) }
    }

    /**
     * The key hidden in the picture [pixels] gives (on [io]): seconds, with
     * "Hiding the key in your picture". A picture that can't hold the key
     * stays on the choice, saying so.
     */
    private fun hideKey(pixels: () -> com.vulti.app.PictureCodec.Pixels?) {
        val s = screen as? Screen.KeyPicture ?: return
        if (s.image != null || s.hiding) return
        // A picture key passed on by its connections: only while it lives here.
        val link = pictureLink
        if (s.key == null) return
        val key = if (link != null) link.startHiding() ?: return else s.key
        val hiding = Screen.KeyPicture(key, hiding = true)
        show(hiding)
        io.execute {
            val result: Any = try {
                val px = pixels() ?: throw IllegalArgumentException("not a picture")
                val m = Emergency.hide(key, px.rgba, px.width, px.height)
                val bmp = com.vulti.app.PictureCodec.bitmap(m.rgba, m.width.toInt(), m.height.toInt())
                // Its file, as Save to Files writes it: what the other devices are sent.
                bmp to com.vulti.app.PictureCodec.png(bmp)
            } catch (e: com.vulti.engine.PictureCantHoldException) {
                Emergency.PICTURE_CANT_HOLD
            } catch (e: IllegalArgumentException) {
                "That file isn't a picture"
            } catch (e: Exception) {
                Log.w(TAG, "hide: ${e::class.java.simpleName}")
                Emergency.PICTURE_CANT_HOLD
            }
            onMain {
                val made = result as? Pair<*, *>
                // The first picture made here tells the other devices ("picture_made"); each picture made here
                // goes to them, whole, right after (n = 1, 2, ...).
                link?.hidden(made != null)
                if (made != null) link?.sendPicture(made.second as ByteArray)
                if (screen !== hiding) return@onMain
                if (made != null) {
                    // An export guest of a two-device vault: its run now ends with the check.
                    guestCheck?.let { keyCheck = it; guestCheck = null }
                    show(Screen.KeyPicture(key, made.first as android.graphics.Bitmap, png = made.second as ByteArray))
                } else if (link != null && link.dropped && !link.made) {
                    // Made on another device, or the connection closed, while this one was hiding: no new try here.
                    stack.clear()
                    show(link.madeOn?.let { madeOnScreen(it, link) } ?: Screen.NoPictureHere(link.noPictureLine))
                } else show(Screen.KeyPicture(key, error = result as String))
            }
        }
    }

    /** Choose image, on the home screen: the system photo picker. */
    fun choosePicture() {
        if (vault != null && screen != Screen.Scan) return
        // The check's Scan may run while the new vault is unlocked: the picker must not lock it.
        if (checking) { checkChoosePicture(); return }
        ui?.pickPicture()
    }

    /**
     * The picked image: read here, before anything else. Holds a key: only
     * the vault name is asked. Holds none (or is not an image): one message.
     */
    fun picturePicked(bytes: ByteArray?) {
        // A picture for a note.
        notePictureDone?.let { done ->
            notePictureDone = null
            inSystemDialog = false
            if (bytes != null) addNotePicture(bytes, done)
            return
        }
        // Upload a picture, on the picture key's screen: the picture the key is hidden in.
        (screen as? Screen.KeyPicture)?.let { if (it.image == null && !it.hiding) { hideKeyInUploaded(bytes); return } }
        // The picture was made on another device (or the connection closed) while the picker was open.
        if (screen is Screen.PictureMadeOn || screen is Screen.NoPictureHere) { inSystemDialog = false; return }
        if (checking && (screen is Screen.CheckKey || screen == Screen.Scan)) { checkPicture(bytes); return }
        if (bytes == null || (vault != null && screen != Screen.Scan)) return
        show(Screen.Busy())
        io.execute {
            val px = com.vulti.app.PictureCodec.rgba(bytes)
            // A Vulti QR in the image goes on as if the camera had read it.
            val qr = px?.let { com.vulti.app.PictureCodec.qrText(it) }
            if (qr != null) { onMain { scanned(qr) }; return@execute }
            val key = if (vault != null) null else try {
                px ?: throw NoKeyInPictureException()
                Emergency.openPicture(px.rgba, px.width, px.height)
            } catch (e: Exception) { null }
            onMain {
                stack.clear()
                if (key == null) show(Screen.Result(false, NoKeyInPictureException().message ?: ""))
                else show(Screen.OpenPicture(key))
            }
        }
    }

    /** Open on the picture's "Emergency key" screen: "Open <vault>?", then the vault opens here alone. */
    fun openWithPicture(typed: String, error: (String) -> Unit) {
        val s = screen as? Screen.OpenPicture ?: return
        val name = asVaultName(typed) ?: return error("Not a vault name")
        val u = ui ?: return
        val key = s.key
        u.authenticate("Open $name?") { ok ->
            if (!ok) { key.destroy(); home(); return@authenticate }
            quick.approved()
            show(Screen.Busy())
            run(false, name) { _, at ->
                var kept = false
                try {
                    if (!at.hasVault) { kept = true; offerRestore(at, name, key, picture = true) }
                    else try { Emergency.recover(vaults, at, key) } catch (e: StaleKeyException) {
                        at.close(); Outcome.Failed(STALE_KEY)
                    } catch (e: Throwable) { at.close(); throw e }
                } finally { if (!kept) key.destroy() }
            }
        }
    }

    /**
     * Open on the "Emergency key" screen: the passphrase is checked first
     * ("Wrong passphrase", before biometrics), then "Open <vault>?", then the
     * vault opens here alone, with no link.
     */
    fun openWithKey(text: String, passphrase: String, typed: String, error: (String) -> Unit) {
        val name = asVaultName(typed) ?: return error("Not a vault name")
        val u = ui ?: return
        show(Screen.Busy())
        io.execute {
            val key = try { Emergency.open(text, passphrase) } catch (e: WrongPassphraseException) { null } catch (e: Exception) { null }
            onMain {
                if (key == null) { show(Screen.Result(false, "Wrong passphrase")); return@onMain }
                u.authenticate("Open $name?") { ok ->
                    if (!ok) { key.destroy(); home(); return@authenticate }
                    quick.approved()
                    run(false, name) { _, at ->
                        var kept = false
                        try {
                            if (!at.hasVault) { kept = true; offerRestore(at, name, key, picture = false) }
                            else try { Emergency.recover(vaults, at, key) } catch (e: StaleKeyException) {
                                at.close(); Outcome.Failed(STALE_KEY)
                            } catch (e: Throwable) { at.close(); throw e }
                        } finally { if (!kept) key.destroy() }
                    }
                }
            }
        }
    }

    /**
     * Save image on the emergency key screen (the QR, or the picture): the
     * PNG straight into the gallery (Pictures), as Apple's Save Image puts
     * it in Photos. Android's share sheet has no "save to gallery". The
     * picture's file has a plain name, no Vulti folder and no metadata;
     * the bytes go in as they are, never re-encoded.
     */
    fun saveKeyImage() {
        val s = screen
        if (s !is Screen.EmergencyKeyCode && s !is Screen.KeyPicture) return
        io.execute {
            val saved = try { saveToGallery(keyImagePng(s), keyImageName(s)) } catch (e: Exception) { false }
            onMain {
                android.widget.Toast.makeText(app, if (saved) "Saved to your gallery" else "Couldn't save to your gallery",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** A PNG into the shared Pictures folder (no permission needed from Android 10). */
    private fun saveToGallery(png: ByteArray, name: String): Boolean {
        val resolver = app.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES)
            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Images.Media.getContentUri(
            android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { it.write(png) } ?: throw java.io.IOException("no stream")
            resolver.update(uri, android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    /** The key's PNG while the "save as" dialog is up for Save to Files. */
    private var keyPng: ByteArray? = null

    /**
     * Save to Files on the emergency key screen: the system "save as"
     * dialog, then the PNG written into the chosen file. The device is
     * locked here, so this does not go through the vault's export.
     */
    fun saveKeyFile() {
        val s = screen
        if (s !is Screen.EmergencyKeyCode && s !is Screen.KeyPicture) return
        val u = ui ?: return
        io.execute {
            val png = try { keyImagePng(s) } catch (e: Exception) { null }
            onMain {
                if (png == null || screen !== s) return@onMain
                keyPng = png
                inSystemDialog = true
                if (!u.exportFile(keyImageName(s), "image/png")) { inSystemDialog = false; keyPng = null }
            }
        }
    }

    private fun keyImagePng(s: Screen): ByteArray {
        if (s is Screen.KeyPicture) s.png?.let { return it }
        val bmp = if (s is Screen.KeyPicture) s.image ?: throw IllegalStateException("no picture yet")
            else com.vulti.app.qrBitmap((s as Screen.EmergencyKeyCode).qr, 1024)
        return com.vulti.app.PictureCodec.png(bmp)
    }

    private fun keyImageName(s: Screen) = if (s is Screen.KeyPicture) "picture.png" else "emergency-key.png"

    /** A key PNG waiting for Save to Files, and a share copy older builds left in the cache. */
    private fun dropKeyImage() {
        keyPng = null
        try { java.io.File(app.cacheDir, "share").deleteRecursively() } catch (e: Exception) {}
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
    /** Share with a phone is running, from its code to its end. */
    @Volatile private var hostingShare = false

    /**
     * In the middle of something another device may be part of: a pair (unlock or setup code, Add device,
     * a second device), a share, a code ask, or a sync moving data. The screen stays on, leaving the app
     * neither locks nor cancels it, and auto-lock waits until it is over.
     */
    fun midFlow(): Boolean {
        if (running || hostingShare || syncing()) return true
        val s = screen
        return s is Screen.Busy || s is Screen.ShowCode || s is Screen.ShareCode || s is Screen.ShareAsk ||
            (s is Screen.Sharing && s.end == com.vulti.app.ui.ShareEnd.RUNNING) ||
            s is Screen.CodeAsk || s is Screen.MemberAsk || s == Screen.SecondDevice
    }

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
        onWorker {
            val outcome = try {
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
                vaultsChanged()
                sharedByCache = null
                qrRunning(false)
                updateReminder()
            }
            if (outcome != null) Log.i(TAG, "outcome: $outcome")
            onMain {
                when (outcome) {
                    null -> {}
                    is Outcome.SetupDone -> {
                        stack.clear()
                        val opened = outcome.vault
                        if (opened != null) {
                            // Two devices: its own share and the key's opened the vault here, as on
                            // the host (no link, no emergency banner); then the key screens too.
                            adopt(opened, null)
                            if (outcome.emergency != null && outcome.check != null && foreground) {
                                setupKey = outcome.emergency
                                keyCheck = outcome.check
                                startPictureLink(outcome.link)
                                show(Screen.SaveKey)
                            } else {
                                outcome.link?.close()
                                outcome.emergency?.destroy()
                                outcome.check?.close()
                                if (!foreground) lock()
                            }
                        } else {
                            outcome.link?.close()
                            outcome.emergency?.destroy()
                            outcome.check?.close()
                            // An older host keeps the key to itself.
                            show(Screen.Result(true, "Vault created",
                                if (outcome.twoDevices && outcome.emergency == null) "Finish on your other device: save the emergency key" else null))
                        }
                    }
                    is Outcome.AlonePrepared -> {
                        // One device: the key screens; nothing is saved until the code and the key are checked.
                        if (foreground) {
                            alone = outcome.setup
                            setupKey = outcome.setup.qrKey
                            oneStep = OneStep.QR
                            stack.clear()
                            show(Screen.SaveKey)
                        } else outcome.setup.discard()
                    }
                    is Outcome.RestorePrepared -> {
                        // Restore on a new device: the one-device setup's key screens, with the new keys.
                        val r = restoreRead
                        if (foreground && r != null) {
                            restoreRead = null
                            r.first.destroy()
                            restoreFile = r.uri?.let { it to outcome.restored.files }
                            alone = outcome.restored.setup
                            setupKey = outcome.restored.setup.qrKey
                            oneStep = OneStep.QR
                            stack.clear()
                            show(Screen.SaveKey)
                        } else outcome.restored.setup.discard()
                    }
                    is Outcome.NewKeysMade -> {
                        // Make a new code and key: the key screens; nothing is saved until the new code and key are checked.
                        if (foreground) {
                            newKeys = outcome.keys
                            oneStep = OneStep.QR
                            stack.clear()
                            show(Screen.SaveKey)
                        } else outcome.keys.discard()
                    }
                    is Outcome.SetupHosted -> {
                        // This device made the vault: unlocked here, with no link.
                        adopt(outcome.vault, null)
                        if (outcome.emergency != null && foreground) {
                            setupKey = outcome.emergency
                            keyCheck = outcome.check
                            startPictureLink(outcome.link)
                            show(Screen.SaveKey)
                        } else {
                            outcome.link?.close()
                            outcome.emergency?.destroy()
                            outcome.check?.close()
                            if (!foreground) lock()
                        }
                    }
                    is Outcome.Unlocked -> {
                        adopt(outcome.vault, outcome.link)
                        if (!foreground) lock() // finished after the app went to the background
                    }
                    // Every device ends unlocked under the new name (APP-PROTOCOL.md "Ending unlocked").
                    // Left locked (an older device): the new name on this screen only, until Done or the background.
                    is Outcome.Renamed -> {
                        stack.clear()
                        val opened = outcome.vault
                        if (opened != null) { adopt(opened, null); if (!foreground) lock() }
                        else show(Screen.Result(true, "Renamed", "Unlock with ${outcome.newName} from now on"))
                    }
                    // Add device. Every device ends unlocked, in the list or the new key's screens first;
                    // left locked (an older device), the result.
                    is Outcome.Added, is Outcome.AddedDevice -> {
                        stack.clear()
                        val opened = (outcome as? Outcome.Added)?.vault ?: (outcome as? Outcome.AddedDevice)?.vault
                        if (opened != null) adopt(opened, null)
                        // A one-device vault (SPEC.md 6.27): the new emergency key, shown here and on the new device.
                        val newKey = (outcome as? Outcome.AddedDevice)?.key
                        val newCheck = (outcome as? Outcome.AddedDevice)?.check
                        if (newKey != null && newCheck != null && foreground) {
                            setupKey = newKey
                            keyCheck = newCheck
                            show(Screen.SaveKey)
                        } else if (opened != null) {
                            newKey?.destroy(); newCheck?.close()
                            if (!foreground) lock()
                        } else {
                        newKey?.destroy(); newCheck?.close()
                        show(Screen.Result(true, "Device added", when {
                            // A two-device vault has its two devices again: the next export makes its key.
                            addingWithKey && addingToOne -> "Your vault is on two devices now, and your old code and key no longer open it"
                            addingWithKey && addingToTwo -> "Now export a new emergency key with both devices"
                            addingWithKey -> "Add your third device the same way, then export a new emergency key"
                            addingToTwo -> "Your vault now has three devices. Export a new emergency key if you want one"
                            else -> "Your lost device can no longer unlock the vault"
                        }))
                        }
                    }
                    is Outcome.AddedHere -> {
                        stack.clear()
                        // Opened here with its passwords; added to a one-device vault, the new key
                        // shown here too (as a two-device setup's guest does).
                        val opened = outcome.vault
                        if (opened != null) adopt(opened, null)
                        val k = outcome.key
                        val c = outcome.check
                        if (k != null && c != null && foreground) {
                            setupKey = k
                            keyCheck = c
                            show(Screen.SaveKey)
                        } else if (opened != null) {
                            k?.destroy(); c?.close()
                            if (!foreground) lock()
                        } else {
                            k?.destroy(); c?.close()
                            show(Screen.Result(true, "Device added", "Unlock with one of your devices to bring your passwords over"))
                        }
                    }
                    // Export emergency key: every device ends unlocked (an older device: locked), with
                    // the key on this screen only; Done goes to the list.
                    // Two devices: the key screens end with the check (closed with them).
                    is Outcome.EmergencyKeyMade -> {
                        stack.clear()
                        outcome.vault?.let { adopt(it, null) }
                        keyCheck = outcome.check
                        keyUnconfirmed = outcome.unconfirmedLine
                        if (foreground) show(Screen.EmergencyKeyCode(outcome.qr)) else if (vault != null) lock() else home()
                    }
                    is Outcome.EmergencyPictureMade -> {
                        // Every device that took part shows the picture choice; the connections stay open
                        // through the key screens. A guest's check (two devices) waits for a picture made here.
                        stack.clear()
                        outcome.vault?.let { adopt(it, null) }
                        val link = outcome.link
                        if (link == null || link.isHost) keyCheck = outcome.check else guestCheck = outcome.check
                        keyUnconfirmed = outcome.unconfirmedLine
                        if (foreground) {
                            startPictureLink(link)
                            show(Screen.KeyPicture(outcome.picture))
                        } else { link?.close(); if (vault != null) lock() else home() }
                    }
                    is Outcome.EmergencyMade -> { stack.clear(); show(Screen.Result(true, "Emergency key made")) }
                    is Outcome.Recovered -> {
                        emergency = outcome.emergency
                        adopt(outcome.vault, null)
                        if (!foreground) lock()
                    }
                    is Outcome.Denied -> show(Screen.Result(false, "Denied"))
                    is Outcome.Cancelled -> home()
                    is Outcome.Failed -> show(Screen.Result(false, failureLine(outcome.reason, setup)))
                    is Outcome.Linked -> outcome.link.bye() // only from startLinkHost
                    // Only from the share runs below.
                    is Outcome.SharedWith, is Outcome.SharedBy, Outcome.NotShared, Outcome.NoLongerShared -> home()
                }
                addingWithKey = false
                addingToTwo = false
            }
        }
    }

    var onWifi: () -> Boolean = { true }

    /** This phone has a tailcat address: mobile data is enough ([tailcatReady]). */
    fun hasTailcat(): Boolean = tailcatReady

    private fun failureLine(reason: String, setup: Boolean): String = when (reason) {
        "no hub found" -> if (setup) "Other device not found. Same Wi-Fi? Vulti open?" else "Not found. Same Wi-Fi? Vulti open?"
        "no vault" -> "No vault on this device"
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
        STALE_KEY -> STALE_KEY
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

    /** [l] is null when the vault was opened with the emergency key (no link). */
    private fun adopt(uv: VaultSession, l: Link?) {
        vault = uv
        link = l
        decoyOnly = false
        sharedOnly = false
        backupLater = false
        // Every unlock, real or decoy, leaves the same trace in the files.
        io.execute { try { vaults.level() } catch (e: Exception) { Log.w(TAG, "level: ${e::class.java.simpleName}") } }
        // A phone has one real vault, and it is the one Get and Add use.
        // Done here, before the first contents arrive, so the quick store is built from it.
        if (!uv.isDecoy) try { vaults.setMain(uv.vaultBytes) } catch (e: Exception) { Log.w(TAG, "main: ${e::class.java.simpleName}") }
        vaultsChanged()
            sharedByCache = null
        hasOwnCache = null
        derived = null
        held = emptySet()
        uv.listeners.add(object : VaultSession.Listener {
            // Both run on the thread that made the change (io or the link), never on main.
            override fun onContents(contents: VaultContents) {
                if (vault !== uv) return
                val t0 = System.currentTimeMillis()
                // What every render reads, worked out here and not on the main thread.
                derived(uv)
                refreshQuick(contents)
                held = uv.heldBlobs()
                refreshHealth(uv, contents.entries)
                data()
                com.vulti.engine.SyncTrace.say { "app: contents (${contents.entries.size} entries) taken in ${System.currentTimeMillis() - t0} ms" }
            }
            /** A file arrived over the link: its row and detail say "On this device" now. */
            override fun onBlobStored(id: String) {
                if (vault !== uv) return
                held = uv.heldBlobs()
                data()
            }
        })
        if (l != null) startLink(uv, l)
        autoLinks.clear()
        auto { it.setUnlocked(uv, l) }
        // The list shows what this device holds at once; the first reconcile still waits for the other device.
        if (l != null) io.execute { if (vault === uv) uv.preview() }
        // If no initial delta arrives (link dropped at once, or no link), show the list anyway.
        main.postDelayed({ io.execute { if (vault === uv) uv.ensureReady() } }, if (l == null) 0L else 5_000L)
        touch()
        stack.clear()
        show(Screen.VaultList)
        pendingCode?.let { pendingCode = null; push(Screen.AddCode(it)) }
        offerShared()
    }

    private fun startLink(uv: VaultSession, l: Link) {
        l.listeners.add(object : LinkListener {
            override fun onFetch(peerName: String, fetch: Link.Fetch?) = data()
            override fun onMoving(peerName: String, moving: Boolean) = syncMoved()
            override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                data()
                // Synced: record it in the vault for the other devices' Settings.
                val me = deviceId
                if (linked && syncedAtMs > 0 && me != null) io.execute {
                    if (vault === uv) runCatching { uv.noteSynced(me, deviceName, syncedAtMs / 1000) }
                }
            }
        })
        l.start()
    }

    private fun refreshQuick(contents: VaultContents) {
        val v = vault ?: return
        if (!v.ready || v.isDecoy) return
        // Only the main vault feeds the quick store; QuickTier ignores any other.
        try { quick.noteEntries(v.vaultBytes, contents.entries, v) } catch (e: Exception) { return }
        io.execute {
            // A rebuild still running after a second shows a spinner (the first after an import is long).
            val show = Runnable { if (quick.building) { quickBuilding = true; data() } }
            main.postDelayed(show, 1_000L)
            val t0 = System.currentTimeMillis()
            try { quick.rebuildIfApproved() } catch (e: Exception) { Log.w(TAG, "quick rebuild: ${e::class.java.simpleName}") }
            finally {
                com.vulti.engine.SyncTrace.say { "app: quick access rebuild pass took ${System.currentTimeMillis() - t0} ms" }
                main.removeCallbacks(show)
                if (quickBuilding) { quickBuilding = false; data() }
            }
            // Past the approval window (an unlock whose sync took a while): ask now, as the
            // Apple apps do, rather than leave Get and AutoFill without these logins.
            if (quick.needsApproval) onMain { askQuickUpdate(v) }
            // An unlock, or uses another device wrote: this device's Recent into the vault where it has more.
            try { v.shareRecent() } catch (e: Exception) {}
        }
    }

    /**
     * An entry opened: a locked Get lists it first, with its mark. Rebuilt now,
     * with the key answers this unlock already has (no prompt; a store that
     * would need more stays as it was until the next unlock).
     */
    private fun recentToQuick(v: VaultSession) {
        if (vault !== v || !v.ready || v.isDecoy) return
        try { quick.noteEntries(v.vaultBytes, v.contents.entries, v); quick.rebuildIfApproved() }
        catch (e: Exception) { Log.w(TAG, "quick recent: ${e::class.java.simpleName}") }
    }

    /** One "Update quick access" prompt at a time; after a No, none until the next lock (the Lock button still asks). */
    private var askingQuick = false
    private var quickDeclined = false

    private fun askQuickUpdate(v: VaultSession) {
        val u = ui ?: return
        if (vault !== v || !foreground || askingQuick || quickDeclined || inSystemDialog || !quick.needsApproval) return
        askingQuick = true
        u.authenticate("Update quick access") { ok ->
            askingQuick = false
            if (!ok) { quickDeclined = true; return@authenticate }
            if (vault !== v) return@authenticate
            quick.approved()
            io.execute {
                val show = Runnable { if (quick.building) { quickBuilding = true; data() } }
                main.postDelayed(show, 1_000L)
                try { quick.rebuildIfApproved() } catch (e: Exception) { Log.w(TAG, "quick rebuild: ${e::class.java.simpleName}") }
                finally {
                    main.removeCallbacks(show)
                    if (quickBuilding) { quickBuilding = false; data() }
                }
            }
        }
    }

    /** The list's "Preparing Get and AutoFill" spinner: a quick-store rebuild has run for over a second. */
    @Volatile var quickBuilding = false
    /** A locked Get is running: its button shows a spinner. */
    @Volatile var getting = false
        private set

    fun openDetail(id: String) = push(Screen.Detail(id))
    /** A site row of the long list: its logins. */
    fun openSitePage(host: String) = push(Screen.Site(host))
    /** Recent of the unlocked vault: entry id to when it was opened here. */
    fun recentUsed(): Map<String, Long> = vault?.recent ?: emptyMap()
    /** Each opened entry's last use before this open, for the detail's "Last used". */
    fun usedBefore(): Map<String, Long> = vault?.usedBefore?.toMap() ?: emptyMap()
    fun openEdit(id: String?) = push(Screen.Edit(id))
    /** "+", Card / ID / Wi-Fi / Secure note / SSH key. */
    fun openNewItem(kind: String) = push(Screen.Edit(null, kind = kind))

    /** A login's uses for its detail (SPEC.md 6.28), and its line ("Used 23 times · mostly on Pixel"); null while locked. */
    fun usageOf(id: String): Pair<uniffi.vulti_ffi.EntryUsage, String?>? {
        val v = vault ?: return null
        val u = v.usage(id) ?: return null
        return u to uniffi.vulti_ffi.usageLine(u, v.contents.devices)
    }

    /** Retire or Restore (SPEC.md 6.28). Retire leaves the detail for the list, where it no longer shows. */
    fun setRetired(id: String, retired: Boolean) {
        val v = vault ?: return
        val old = v.entry(id) ?: return
        io.execute {
            try { v.setRetired(old, retired) } catch (e: Exception) { Log.w(TAG, "retire: ${e::class.java.simpleName}") }
            data()
        }
        if (retired && (screen as? Screen.Detail)?.id == id) back()
    }
    /** The detail's Label menu: saved at once as an edit of the login, nothing else changed. */
    fun setLabel(id: String, label: String) {
        val v = vault ?: return
        val old = v.entry(id) ?: return
        if (old.label == label) return
        io.execute {
            try { v.setLabel(old, label) } catch (e: Exception) { Log.w(TAG, "label: ${e::class.java.simpleName}") }
            data()
        }
    }
    fun openPending() = push(Screen.Pending)
    fun openSettings() = push(Screen.SettingsPage)
    fun openSharing() = push(Screen.SharingPage)
    fun openSharingKind(kind: String, member: String? = null) = push(Screen.SharingKind(kind, member))
    fun openSharingMember(member: String) = push(Screen.SharingMember(member))
    fun openHealth() = push(Screen.Health)

    // ------------------------------------------------------------- health

    /** Password health of the unlocked vault. Memory only; cleared at lock. */
    private val health = Health()
    private val healthIo = Executors.newSingleThreadExecutor() // the breach check's fetches
    /** The list's "Password health" and the detail's flags; null while locked. */
    @Volatile var healthReport: PasswordHealth? = null
        private set

    /** Settings: the breach check. Off by default; a setting of this phone. */
    var breachCheck: Boolean
        get() = prefs.getBoolean("breach_check", false)
        set(on) {
            prefs.edit().putBoolean("breach_check", on).apply()
            if (!on) health.clear()
            vault?.let { v -> io.execute { refreshHealth(v, v.contents.entries); data() } }
        }

    /** After every change of contents (io or link thread). Never while locked. */
    private fun refreshHealth(v: VaultSession, entries: List<Entry>) {
        if (vault !== v) return
        healthReport = health.report(entries, v.contents.usage)
        if (!breachCheck) return
        healthIo.execute {
            // Network failures are quiet: the report stays as it is.
            if (vault !== v || !breachCheck) return@execute
            if (health.check(entries) && vault === v) { healthReport = health.report(entries, v.contents.usage); data() }
        }
    }
    fun openActivity() = push(Screen.ActivityPage)
    /** Copied from a locked Get: noted for Recent, read at the next unlock (QuickTier.used). */
    fun usedLogin(site: String, username: String) = io.execute { quick.used(site, username) }
    fun openBackup() = push(Screen.BackupPage)
    /** A topic's link to another topic replaces it, so back returns to the list. */
    fun openHelp(kind: com.vulti.engine.HelpPages.Kind, topic: String?) {
        val s = Screen.HelpPage(kind, topic)
        if (topic != null && (screen as? Screen.HelpPage)?.topic != null) show(s) else push(s)
    }

    /** Save from the entry form ("+" or Edit). [loginPage]: the Login page field; only what `normalizeLoginUrl` keeps is stored. */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quickAccess: Boolean, totp: Totp?,
                  loginPage: String, secondFactor: SecondFactor? = null, label: String? = null, error: (String) -> Unit) {
        val v = vault ?: return
        // A new login is kept without a leading "www."; an edit keeps its site as typed.
        val host = siteToHost(site)?.let { if (id == null) withoutWww(it) else it } ?: return error("Not a site")
        val page = normalizeLoginUrl(loginPage, host)
        val alsoForMain = id == null && saveToMain
        io.execute {
            try {
                // Save never uses the decoy vault: the login also waits for the main vault (no key needed).
                if (alsoForMain) try { quick.saveForMain(host, username, password); Reminder.update(app) } catch (e: Exception) {}
                val old = id?.let { v.entry(it) }
                val saved = if (old != null) v.edit(old, host, username, password, notes, quickAccess, totp, page, secondFactor, label ?: old.label)
                else v.add(host, username, password, notes, quickAccess, totp, page, secondFactor, label ?: "")
                onMain { ui?.feel(Feel.CONFIRM); stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) }
            } catch (e: Exception) {
                onMain { error(e.message ?: "Not saved") }
            }
        }
    }

    /**
     * Save from an item's form: id == null adds a new item of [kind]; otherwise Edit. Unlocked only.
     * [keep] (a card or ID; null for other kinds): the photos it had that stay; [photos]: the new
     * ones taken on the form, cleaned here and saved before the item (VaultSession.saveItem).
     */
    fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                 keep: List<String>?, photos: List<com.vulti.app.ui.ScanPhoto>, error: (String) -> Unit) {
        val v = vault ?: return
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val saved = if (keep != null) {
                    val clean = photos.mapNotNull { p ->
                        try { PhotoPrep.clean(p.jpeg, p.rotation, exif = false) } catch (e: Exception) { Log.w(TAG, "photo: ${e::class.java.simpleName}"); null }
                    }
                    v.saveItem(old, kind, title, fields, notes, keep, clean)
                } else if (old != null) v.editItem(old, title, fields, notes) else v.addItem(kind, title, fields, notes)
                onMain { if (vault === v) { ui?.feel(Feel.CONFIRM); stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
            } catch (e: Exception) {
                Log.w(TAG, "save item: ${e::class.java.simpleName}")
                onMain { error("Not saved") }
            }
        }
    }

    // ------------------------------------------------------------- notes (APP-UI.md "Notes")

    /** The note waiting for the photo picker's answer. */
    private var notePictureDone: ((String) -> Unit)? = null

    /** A note's page: add or edit the note, staying on the page. */
    fun saveNote(id: String?, title: String, text: String, saved: (String) -> Unit) {
        val v = vault ?: return
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val e = if (old != null) v.editItem(old, title, old.item?.fields ?: emptyMap(), text)
                else v.addItem("note", title, emptyMap(), text, addFolder)
                onMain { if (vault === v) saved(e.id) }
            } catch (e: Exception) {
                Log.w(TAG, "save note: ${e::class.java.simpleName}")
            }
        }
    }

    /** An emptied note, or pictures a note no longer shows: deleted, and the page stays. */
    fun deleteQuietly(ids: List<String>) {
        val v = vault ?: return
        if (ids.isEmpty()) return
        io.execute {
            ids.forEach { id ->
                try { v.entry(id)?.let { v.delete(it) } } catch (e: Exception) { Log.w(TAG, "delete: ${e::class.java.simpleName}") }
            }
        }
    }

    /** A note's picture, opened in memory. */
    fun notePicture(id: String, done: (ByteArray?) -> Unit) {
        val v = vault ?: return done(null)
        val e = v.entry(id)?.takeIf { it.file != null } ?: return done(null)
        io.execute {
            val bytes = try { v.readFile(e) } catch (x: Exception) { null }
            onMain { if (vault === v) done(bytes) }
        }
    }

    /** Picture, on a note's page: the system photo picker (one image). */
    fun pickNotePicture(done: (String) -> Unit) {
        val u = ui ?: return
        if (vault == null) return
        notePictureDone = done
        inSystemDialog = true
        if (!u.pickPicture()) { inSystemDialog = false; notePictureDone = null }
    }

    /** A picked photo for a note: only its pixels kept (PhotoPrep), sealed as a file in Note pictures. */
    private fun addNotePicture(bytes: ByteArray, done: (String) -> Unit) {
        val v = vault ?: return
        io.execute {
            try {
                val jpeg = PhotoPrep.clean(bytes, 0, exif = true)
                val e = v.addFile("", PhotoClean.name(), PhotoClean.MIME, jpeg, "", com.vulti.notes.NoteMarkdown.PICTURE_FOLDER)
                onMain { if (vault === v) done(e.id) }
            } catch (e: Exception) {
                Log.w(TAG, "note picture: ${e::class.java.simpleName}")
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
        saveEntry(id, old.host, old.username, old.password, old.notes, old.quick, totp, old.loginUrl ?: "", old.secondFactor) {}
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
    fun decoyIds(): Set<String> = vault?.let { derived(it).decoyIds } ?: emptySet()

    /**
     * What the list reads at every render that walks the whole vault (the shared
     * logins and their digest go through the core): made once per change of
     * contents, on the thread that made the change, so a large vault does not
     * hold up the main thread. Recomputed here only if it has not been yet.
     */
    /** Nothing shared, and nothing known to be shareable yet. */
    private val NOT_SHARING = com.vulti.engine.Sharing.View(emptyMap(), emptySet(), null)

    private class Derived(val vault: VaultSession, val contents: VaultContents, val decoyIds: Set<String>,
                          val sharing: com.vulti.engine.Sharing.View, val memberDigests: Map<String, String>) {
        val sharedIds: Set<String> get() = sharing.shared
    }
    @Volatile private var derived: Derived? = null

    private fun derived(v: VaultSession): Derived {
        val c = v.contents
        derived?.let { if (it.vault === v && it.contents === c) return it }
        // On the main thread (a render) never: the digest waits for the vault, which a first
        // reconcile holds for a second or more. The last one made for this vault, or nothing
        // shared yet, until the change's own thread has made it and renders again.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            derived?.let { if (it.vault === v) return it }
            io.execute { if (vault === v) { derived(v); data() } }
            return Derived(v, c, v.decoyIds(), NOT_SHARING, emptyMap())
        }
        return Derived(v, c, v.decoyIds(),
            // The whole entries, never a filtered list: a photo is known only from its card or ID.
            try { com.vulti.engine.Sharing.view(c.shared, c.entries) } catch (e: Exception) { NOT_SHARING },
            try { v.memberDigests() } catch (e: Exception) { emptyMap() }).also { derived = it }
    }

    /** "Show in decoy", Add to decoy, Remove from decoy. No confirmation. Never for a file. The same in either vault. */
    // ------------------------------------------------------------- folders

    /** The list shows its "Files" side, the file explorer (else Passwords). Back to Passwords at lock. */
    var filesMode = false
    /** The folder the explorer shows ("" for the top). Back to the top at lock. */
    var fileFolder = ""

    /** Where a file added now goes: the open folder on the Files side, the top from Passwords. */
    private val addFolder: String get() = if (filesMode) fileFolder else ""

    /**
     * Folders made here that hold no file yet (APP-UI.md "Files"): in memory
     * only, gone at lock, so no folder name outlives the vault it was made in
     * (the decoy never sees the real vault's). A folder reaches the others with its first file.
     */
    private var emptyFolders: Set<String> = emptySet()

    /** Every folder the explorer shows: those the files sit in, their parents and the empty ones. */
    fun fileFolders(): Set<String> {
        // Read at every render: walked once per change of the entries or the empty folders.
        val entries = entries()
        val empty = emptyFolders
        foldersMemo?.let { (e, f, folders) -> if (e === entries && f === empty) return folders }
        return FileTree.folders(entries, empty).also { foldersMemo = Triple(entries, empty, it) }
    }
    private var foldersMemo: Triple<List<Entry>, Set<String>, Set<String>>? = null

    /** New Folder: [path] (FileTree.named) as an empty folder. */
    fun newFolder(path: String) {
        if (path.isEmpty()) return
        emptyFolders = emptyFolders + path
        data()
    }

    /** Rename folder [from] to [to], with what is inside it. */
    fun renameFolder(from: String, to: String) { if (from != to) moveFolder(from, to) }

    /** Delete folder [path]: its files and folders move up one level; nothing is deleted. */
    fun deleteFolder(path: String) = moveFolder(path, FileTree.parent(path))

    private fun moveFolder(from: String, to: String) {
        emptyFolders = emptyFolders.map { FileTree.moved(it, from, to) }.filter { it.isNotEmpty() }.toSet()
        val v = vault ?: return data()
        val changed = FileTree.movedFiles(v.contents.entries, from, to)
        if (changed.isEmpty()) return data()
        io.execute {
            try { v.moveFiles(changed) } catch (e: Exception) { Log.w(TAG, "folder: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** Move to: file [id] into [folder]. */
    fun moveFile(id: String, folder: String) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                val was = FileTree.folder(e) ?: return@execute
                if (was != folder) v.moveFiles(listOf(FileTree.placed(e, folder)))
            } catch (e: Exception) { Log.w(TAG, "move file: ${e::class.java.simpleName}") }
            data()
        }
    }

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

    /** Settings, "Use retired logins as decoy". */
    fun decoyRetired(): Boolean = vault?.decoyRetired() == true

    fun setDecoyRetired(on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setDecoyRetired(on) } catch (e: Exception) { Log.w(TAG, "decoy retired: ${e::class.java.simpleName}") }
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
                val sites = quick.sharedSites(notes = true)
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

    /** Ids of what other people get, of any kind (the row label, the switch and the filter). */
    fun sharedIds(): Set<String> = vault?.let { derived(it).sharedIds } ?: emptySet()

    /** The Sharing pane's kinds, switches and counts, and which entries can be shared at all. */
    fun sharing(): com.vulti.engine.Sharing.View = vault?.let { derived(it).sharing } ?: NOT_SHARING

    /** "Shared with": phones and Mac accounts. */
    fun members(): List<SharedMember> = vault?.sharedState()?.members ?: emptyList()

    /** What members get now, as a digest: a member whose `synced` equals it is up to date. "" when locked. */
    fun memberDigests(): Map<String, String> = vault?.let { derived(it).memberDigests } ?: emptyMap()

    /** Share / Stop sharing on a row, the "Shared" switch on the detail and in the pane's lists. No confirmation. */
    fun setShared(id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                v.setShared(e, on)
            } catch (e: Exception) {
                Log.w(TAG, "share: ${e::class.java.simpleName}")
            }
            data()
        }
    }

    /** A member's page, a "Shared" switch in one of its kind lists: its own choice. */
    fun setMemberShared(member: String, id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.entry(id)?.let { v.setShared(it, on, member) } } catch (e: Exception) { Log.w(TAG, "share: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** A member's page: a kind's switch (null [kind]: Everything), in its own choice. */
    fun setMemberShareKind(member: String, kind: String?, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { if (kind == null) v.setShareEverything(on, member) else v.setShareKind(kind, on, member) }
            catch (e: Exception) { Log.w(TAG, "share kind: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** A member's "Same as everyone else" ([same]). */
    fun setOwnChoice(member: String, same: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setOwnChoice(member, !same) } catch (e: Exception) { Log.w(TAG, "own choice: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** What member [id] gets, for its page and its kind lists. Null when locked or not a member. */
    fun memberSharing(id: String): com.vulti.engine.Sharing.View? {
        val v = vault ?: return null
        val s = v.sharedState()
        if (s.members.none { it.id == id }) return null
        return com.vulti.engine.Sharing.view(uniffi.vulti_ffi.memberShare(s, id), v.contents.entries)
    }

    /** A kind's switch in the Sharing pane ("login": Logins). */
    fun setShareKind(kind: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setShareKind(kind, on) } catch (e: Exception) { Log.w(TAG, "share kind: ${e::class.java.simpleName}") }
            data()
        }
    }

    /** The pane's Everything switch. */
    fun setShareEverything(on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setShareEverything(on) } catch (e: Exception) { Log.w(TAG, "share everything: ${e::class.java.simpleName}") }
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
        hostingShare = true
        runningSetup = false
        cancelRequested = false
        val fromPane = screen == Screen.SharingPage
        push(Screen.Busy())
        qrRunning(true)
        val l = object : EngineListener {
            override fun onQr(qr: String) = onMain { if (vault === v) show(Screen.ShareCode(qr)) }
            override fun onShareAsk(name: String) = onMain { if (vault === v) show(Screen.ShareAsk(name)) }
            // The other phone's progress, as the picture it shows, from this side.
            override fun onShareSending(progress: com.vulti.engine.ShareProgress) {
                sendProgress = progress
                onMain { if (vault === v && running) show(Screen.Sharing(progress, sending = true)) }
            }
        }
        sendProgress = null
        onWorker {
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
                hostingShare = false
                qrRunning(false)
            }
            Log.i(TAG, "outcome: $outcome")
            onMain {
                if (vault !== v) return@onMain
                when (outcome) {
                    // The picture ends where it was: ticked, or red at its step.
                    is Outcome.SharedWith -> {
                        val p = sendProgress
                        if (p != null) show(Screen.Sharing(p.copy(step = com.vulti.engine.ShareProgress.Step.RECEIVING,
                            done = p.total), com.vulti.app.ui.ShareEnd.DONE, "Shared with ${outcome.name}", sending = true))
                        else show(Screen.Result(true, "Shared with ${outcome.name}"))
                    }
                    is Outcome.Failed -> {
                        val p = sendProgress
                        if (p != null) show(Screen.Sharing(p, com.vulti.app.ui.ShareEnd.FAILED, failureLine(outcome.reason, false), sending = true))
                        else show(Screen.Result(false, failureLine(outcome.reason, false)))
                    }
                    // Cancel, or Don't: back to Settings, or to its Sharing pane when the code was shown from there.
                    else -> {
                        stack.clear(); stack.addLast(Screen.VaultList)
                        if (fromPane) { stack.addLast(Screen.SettingsPage); show(Screen.SharingPage) } else show(Screen.SettingsPage)
                    }
                }
            }
        }
    }

    /**
     * A tap on the link status (APP-UI.md "Link status"): the open vault shows
     * its unlock code again; another device of the vault scans it, opens, and
     * links with this phone, which stays unlocked.
     */
    fun startLinkHost() {
        val v = vault ?: return
        if (running) return
        running = true
        runningSetup = false
        cancelRequested = false
        push(Screen.Busy())
        qrRunning(true)
        val l = object : EngineListener {
            override fun onQr(qr: String) = onMain { if (vault === v) show(Screen.ShowCode(qr)) }
            override fun onGuestConnected() = onMain { if (vault === v) show(Screen.Busy("Approve on your other device")) }
        }
        onWorker {
            val outcome = try {
                val e = newEngine(l)
                engine = e
                if (cancelRequested) Outcome.Cancelled else e.hostLink(v)
            } catch (t: Throwable) {
                Log.e(TAG, "link host: ${t::class.java.simpleName}")
                Outcome.Failed("failed")
            } finally {
                engine = null
                running = false
                qrRunning(false)
            }
            Log.i(TAG, "outcome: $outcome")
            onMain {
                if (vault !== v) { (outcome as? Outcome.Linked)?.link?.bye(); return@onMain }
                when (outcome) {
                    is Outcome.Linked -> {
                        // The QR link's place when it is free; beside it otherwise, like an automatic link.
                        if (link?.linked == true) autoLinks.add(outcome.link) else link = outcome.link
                        startLink(v, outcome.link)
                    }
                    is Outcome.Failed -> { show(Screen.Result(false, failureLine(outcome.reason, false))); return@onMain }
                    else -> {}
                }
                stack.clear()
                show(Screen.VaultList)
            }
        }
    }

    /** Share host: the other phone's last progress, for the picture at the end. */
    @Volatile private var sendProgress: com.vulti.engine.ShareProgress? = null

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
    /** Share guest: the last step reached, for the picture at the end. */
    @Volatile private var shareProgress = com.vulti.engine.ShareProgress(com.vulti.engine.ShareProgress.Step.FINDING)

    private fun joinShare(scan: Scanned) {
        if (ui == null) return home()
        shareProgress = com.vulti.engine.ShareProgress(com.vulti.engine.ShareProgress.Step.FINDING)
        show(Screen.Sharing(shareProgress))
        kotlin.run {
            running = true
            runningSetup = false
            cancelRequested = false
            qrRunning(true)
            onWorker {
                val outcome = try {
                    val e = newEngine()
                    engine = e
                    if (cancelRequested) Outcome.Cancelled else e.joinShare(scan.qr, scan.tailcat)
                } catch (t: Throwable) {
                    Log.e(TAG, "share: ${t::class.java.simpleName}")
                    Outcome.Failed(when {
                        t is VultiException.DeviceKey -> "not approved"
                        t is com.vulti.engine.RemoteError -> t.reason
                        t is com.vulti.engine.ProtocolException -> t.message ?: "failed"
                        else -> "failed"
                    })
                } finally {
                    engine = null
                    running = false
                    vaultsChanged()
                    sharedByCache = null
                    sharedSites = null
                    qrRunning(false)
                }
                if (outcome is Outcome.SharedBy) prefs.edit().putLong("member_updated", System.currentTimeMillis()).apply()
                Log.i(TAG, "outcome: $outcome")
                onMain {
                    stack.clear()
                    val p = shareProgress
                    val failed = com.vulti.app.ui.ShareEnd.FAILED
                    when (outcome) {
                        is Outcome.SharedBy -> show(Screen.Sharing(p.copy(step = com.vulti.engine.ShareProgress.Step.RECEIVING),
                            com.vulti.app.ui.ShareEnd.DONE, if (outcome.updated) "Updated" else "Shared by ${outcome.from}"))
                        Outcome.NotShared -> show(Screen.Sharing(p, failed, "Not shared"))
                        Outcome.NoLongerShared -> show(Screen.Sharing(p, failed, "No longer shared"))
                        is Outcome.Failed -> show(Screen.Sharing(p, failed, failureLine(outcome.reason, false)))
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
            updateReminder()
            vaultsChanged()
            sharedByCache = null
            sharedSites = null
            withMeOnly = false
            // Unlocked: back to the vault list; locked: the home screen.
            onMain { if (vault != null) data() else { stack.clear(); show(Screen.Home()) } }
        }
    }

    // ------------------------------------------------------------- files

    /** The picker was opened from the locked home's "+": its file is a locked save. Memory only. */
    private var pickingLocked = false

    /** "+", File; locked (the locked home's "+"), with a vault of this phone's own: the picked file is saved locked. */
    fun pickFile() {
        val u = ui ?: return
        pickingLocked = vault == null
        if (pickingLocked && !hasOwnVault()) { pickingLocked = false; return }
        inSystemDialog = true
        if (!u.pickFile()) { inSystemDialog = false; pickingLocked = false }
    }

    /** A picked file's name, the provider's size (null: not given) and its bytes (null: unreadable; over [max]: too large). On the io thread. */
    private fun readPicked(uri: Uri, max: Long): Triple<String, Long?, ByteArray?> {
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
        if (size != null && size > max) return Triple(fileName, size, null)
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
        return Triple(fileName, size, bytes)
    }

    /**
     * The locked home's "+", File, after the picker: the same locked save as
     * a file shared to the locked app ([saveSharedLocked]): one user check,
     * then [QuickTier.saveLockedFile] into the inbox with its unsynced note.
     */
    private fun lockedFilePicked(uri: Uri) {
        io.execute {
            val max = maxFileSize().toLong()
            val (fileName, size, bytes) = readPicked(uri, max)
            val mime = try { app.contentResolver.getType(uri) } catch (e: Exception) { null } ?: ""
            onMain {
                if (vault != null || !hasOwnVault()) return@onMain
                when {
                    size != null && size > max || bytes != null && bytes.size > max -> saveSharedLocked(emptyList(), fileName)
                    bytes == null -> {} // unreadable: the home stays
                    else -> saveSharedLocked(listOf(Picked(fileName, mime, bytes)), null)
                }
            }
        }
    }

    /** The picker's answer (null: cancelled). Over 16 MB is refused before reading where the provider gives the size. */
    fun filePicked(uri: Uri?) {
        inSystemDialog = false
        if (restoreChoosing) { restoreChoosing = false; if (uri != null) restoreBackupChosen(uri); return }
        if (restoring) { restoring = false; if (uri != null) restoreFrom(uri); return }
        if (importing) { importing = false; if (uri != null) importFrom(uri); return }
        if (importingCodes) { importingCodes = false; if (uri != null) importCodesFrom(uri); return }
        val locked = pickingLocked
        pickingLocked = false
        if (locked) { if (uri != null && vault == null) lockedFilePicked(uri); return }
        val v = vault ?: return
        if (uri == null) return
        io.execute {
            val r = app.contentResolver
            val max = maxFileSize().toLong()
            val (fileName, size, bytes) = readPicked(uri, max)
            if (size != null && size > max) {
                onMain { if (vault === v) push(Screen.AddFile(fileName, size, tooLarge = true)) }
                return@execute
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

    // ------------------------------------------------------------- shared files

    /** Files shared to Vulti (share sheet, Open with) that wait for an unlock. Memory only. */
    private var sharedFiles: List<Picked> = emptyList()
    private var sharedTooLarge: String? = null

    /**
     * Files another app shared with Vulti. They are read into memory at once
     * (the permission to read them ends with the share). Unlocked: one opens
     * the file form, several are each saved as their own file. Locked: held
     * until the next unlock.
     */
    fun filesShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val targets = dropTargets()
        if (targets.isNotEmpty() && ui != null) { io.execute { spoolIncoming(uris, targets) }; return }
        io.execute {
            val r = app.contentResolver
            val max = maxFileSize().toLong()
            var tooLarge: String? = null
            val read = uris.take(SHARE_LIMIT).mapNotNull { uri ->
                val name = try {
                    r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) } else null
                    }
                } catch (e: Exception) { null }?.takeIf { it.isNotBlank() }
                    ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
                val bytes = try {
                    r.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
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
                } catch (e: Exception) { Log.w(TAG, "shared: ${e::class.java.simpleName}"); null }
                when {
                    bytes == null -> null
                    bytes.size > max -> { tooLarge = name; null }
                    else -> Picked(name, r.getType(uri) ?: "", bytes)
                }
            }
            onMain {
                if (vault == null && hasOwnVault() && ui != null) { saveSharedLocked(read, tooLarge); return@onMain }
                sharedFiles = read
                sharedTooLarge = tooLarge
                if (vault != null) offerShared()
                else if (read.isNotEmpty() || tooLarge != null) {
                    stack.clear()
                    show(Screen.Home(note = if (read.size > 1) "Unlock to add the files." else "Unlock to add the file."))
                }
            }
        }
    }

    /**
     * Shared while locked, with a vault of this phone's own (as a drop on
     * the locked Mac or desktop): one approval for all of them, then each
     * is a locked save in the inbox ([QuickTier.saveLockedFile]) that joins
     * the vault at its next unlock (an unsynced change). Not approved:
     * nothing is saved and nothing waits.
     */
    private fun saveSharedLocked(files: List<Picked>, tooLarge: String?) {
        stack.clear()
        if (files.isEmpty()) {
            show(Screen.Home(note = if (tooLarge != null) "Too large. 16 MB at most" else null))
            return
        }
        show(Screen.Home())
        val u = ui ?: return
        u.authenticate(if (files.size > 1) "Add ${files.size} files" else "Add ${files[0].name}") { ok ->
            if (!ok) return@authenticate
            io.execute {
                var saved = 0
                for (f in files) {
                    try { quick.saveLockedFile(f.name, f.mime, f.bytes); saved++ }
                    catch (e: Exception) { Log.w(TAG, "locked file: ${e::class.java.simpleName}") }
                }
                updateReminder()
                val failed = files.size - saved
                val note = when {
                    saved == 0 -> if (failed == 1) "Not saved" else "$failed files were not saved"
                    saved == 1 -> "Saved. Joins the vault at next unlock."
                    else -> "$saved files saved. They join the vault at next unlock."
                } + if (saved > 0 && failed > 0) " $failed not saved." else ""
                onMain { if (vault == null) { stack.clear(); show(Screen.Home(note = note)) } }
            }
        }
    }

    /** The shared files, now that the vault is open. */
    private fun offerShared() {
        val v = vault ?: return
        val files = sharedFiles
        val big = sharedTooLarge
        sharedFiles = emptyList()
        sharedTooLarge = null
        when {
            files.size == 1 -> {
                stack.clear(); stack.addLast(Screen.VaultList)
                show(Screen.AddFile(files[0].name, files[0].bytes.size.toLong()))
                picked = files[0]
            }
            files.size > 1 -> {
                stack.clear(); show(Screen.VaultList)
                val folder = addFolder
                io.execute {
                    files.forEach { f ->
                        try { v.addFile("", f.name, f.mime, f.bytes, "", folder) }
                        catch (e: Exception) { Log.w(TAG, "add shared: ${e::class.java.simpleName}") }
                    }
                }
            }
            big != null -> {
                stack.clear(); stack.addLast(Screen.VaultList)
                show(Screen.AddFile(big, maxFileSize().toLong() + 1, tooLarge = true))
            }
        }
    }

    // ------------------------------------------------------------- photos

    /** "+", Take Photo. */
    fun takePhoto() {
        if (vault == null) return
        push(Screen.Camera)
    }

    /** "+", Choose from Photos. */
    fun pickPhotos() {
        val u = ui ?: return
        if (vault == null) return
        inSystemDialog = true
        if (!u.pickPhotos()) inSystemDialog = false
    }

    /** The photo picker's answer (empty: cancelled). Each photo is read into memory, never copied to storage. */
    fun photosPicked(uris: List<Uri>) {
        inSystemDialog = false
        val v = vault ?: return
        if (uris.isEmpty()) return
        io.execute {
            // A photo is re-encoded smaller than this; refuse only what cannot be a sane photo.
            val limit = 4 * maxFileSize().toLong()
            val raw = uris.take(PhotoClean.PICK_LIMIT).mapNotNull { uri ->
                try {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (total <= limit) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                        out.toByteArray().takeIf { it.size <= limit }
                    }
                } catch (e: Exception) { Log.w(TAG, "photo: ${e::class.java.simpleName}"); null }
            }
            addPhotos(v, raw.map { it to 0 }, exif = true)
        }
    }

    /** The in-app camera's photo, with how far to turn it. */
    fun photoTaken(jpeg: ByteArray, rotation: Int) {
        val v = vault ?: return
        io.execute { addPhotos(v, listOf(jpeg to rotation), exif = false) }
    }

    /** The camera permission was refused: back to the list. */
    fun cameraDenied() { if (screen == Screen.Camera) back() }

    /**
     * Every photo re-encoded without its metadata (PhotoPrep, PhotoClean).
     * One photo opens the file form, like a picked file; several are each
     * saved at once as their own file entry. On the io thread.
     */
    private fun addPhotos(v: VaultSession, raw: List<Pair<ByteArray, Int>>, exif: Boolean) {
        val folder = addFolder
        val now = System.currentTimeMillis()
        val clean = raw.mapNotNull { (bytes, rotation) ->
            try { PhotoPrep.clean(bytes, rotation, exif) } catch (e: Exception) { Log.w(TAG, "photo: ${e::class.java.simpleName}"); null }
        }
        if (raw.size == 1) {
            val one = clean.firstOrNull()
            onMain {
                if (vault !== v) return@onMain
                if (screen == Screen.Camera) stack.removeLastOrNull()?.let { show(it) }
                if (one == null) return@onMain
                val name = PhotoClean.name(now)
                picked = null
                push(Screen.AddFile(name, one.size.toLong()))
                picked = Picked(name, PhotoClean.MIME, one)
            }
            return
        }
        clean.forEachIndexed { i, jpeg ->
            try { v.addFile("", PhotoClean.name(now, i), PhotoClean.MIME, jpeg, "", folder) }
            catch (e: Exception) { Log.w(TAG, "add photo: ${e::class.java.simpleName}") }
        }
        onMain { if (vault === v) home() }
    }

    /** Save from the file form: add the picked file, or Edit (label and notes only). */
    fun saveFile(id: String?, label: String, notes: String, error: (String) -> Unit) {
        val v = vault ?: return
        val p = picked
        if (id == null && p == null) return error("Not saved")
        val folder = addFolder
        io.execute {
            try {
                val saved = if (id != null) v.editFile(v.entry(id) ?: throw IllegalStateException("gone"), label, notes)
                else v.addFile(label, p!!.name, p.mime, p.bytes, notes, folder)
                // The list has it at once (onContents); its detail opens.
                onMain { if (vault === v) { ui?.feel(Feel.CONFIRM); stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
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

    /**
     * A card's or ID's photo, tapped in its detail or form: shown inside Vulti like
     * any opened photo; not on this device yet, the photo's own detail says so.
     */
    fun openPhoto(id: String) {
        val v = vault ?: return
        val e = v.entry(id) ?: return
        val f = e.file ?: return
        val from = screen
        io.execute {
            val p = try { v.readFile(e)?.let { buildPreview(f, it) } } catch (t: Exception) { null }
            onMain {
                when {
                    vault !== v || screen != from -> p?.close() // locked or moved on meanwhile
                    p == null -> push(Screen.Detail(id))
                    else -> { preview = p; push(Screen.Preview(id)) }
                }
            }
        }
    }

    /** A photo entry's thumbnail, [px] on its longest side; null when it is not on this device. Off the main thread. */
    fun photoThumb(id: String, px: Int): android.graphics.Bitmap? {
        val v = vault ?: return null
        val e = v.entry(id)?.takeIf { it.file != null } ?: return null
        return try { v.readFile(e)?.let { thumbnail(it, px) } } catch (t: Exception) { null }
    }

    /** A file's preview for its detail ([peek]); null when it is not on this device or has none. Off the main thread. */
    fun filePeek(id: String, px: Int): com.vulti.app.ui.FilePeek? {
        val v = vault ?: return null
        val e = v.entry(id) ?: return null
        val f = e.file ?: return null
        if (previewOf(f) == Preview.NONE) return null
        return try { v.readFile(e)?.let { peek(f, it, px) } } catch (t: Exception) { null }
    }

    // A file someone shared with this device (APP-UI.md "Sharing", "A shared file"): its
    // key came in the package and its blob is in member/blobs/, so no unlock is needed.

    /** The shared file's blob has arrived: Open and Save… work. */
    fun sharedFileHere(ref: FileRef): Boolean = try { quick.hasSharedFile(ref) } catch (e: Exception) { false }

    /** Open on a shared file's card: inside Vulti, as an unlocked vault shows its own. [note]: why not ("No preview. Use Export"). */
    fun openSharedFile(ref: FileRef, note: (String) -> Unit) {
        if (previewOf(ref) == Preview.NONE) { note(NO_PREVIEW); return }
        val from = screen
        io.execute {
            val p = try { quick.openSharedFile(ref)?.let { buildPreview(ref, it) } } catch (t: Exception) { null }
            onMain {
                when {
                    screen != from -> p?.close() // moved on meanwhile
                    p == null -> note(NO_PREVIEW)
                    else -> { preview = p; push(Screen.Preview(ref.blob, ref.label)) }
                }
            }
        }
    }

    /** Save… on a shared file's card: the system "save as" dialog, as a file's Export. */
    fun exportSharedFile(ref: FileRef) {
        val u = ui ?: return
        exportShared = ref
        inSystemDialog = true
        if (!u.exportFile(ref.name, ref.mime.ifEmpty { "application/octet-stream" })) { inSystemDialog = false; exportShared = null }
    }
    /** The shared file the "save as" dialog is up for. */
    private var exportShared: FileRef? = null

    /** Export: the system "save as" dialog, prefilled with the file's name. */
    fun exportFile(id: String) {
        val u = ui ?: return
        val f = vault?.entry(id)?.file ?: return
        exportId = id
        inSystemDialog = true
        if (!u.exportFile(f.name, f.mime.ifEmpty { "application/octet-stream" })) { inSystemDialog = false; exportId = null }
    }

    // ------------------------------------------------------------- export (APP-UI.md "Settings")

    private enum class Export { BACKUP, LEAN_BACKUP, CSV }
    /** What the "save as" dialog is up for, when it is not a file's Export. */
    private var pendingExport: Export? = null
    /** The picker is up for Restore from backup. */
    private var restoring = false
    /** One line under Backup and export: what the last backup, restore or CSV did. */
    @Volatile var exportNote: String? = null
        private set
    /** The CSV just written: Settings asks whether to delete it. */
    @Volatile var savedCsv: Uri? = null
        private set
    @Volatile var exportBusy = false
        private set

    /** Include files: how many the backup would hold, and their bytes. */
    fun backupFiles(): Pair<Int, Long> = try { vault?.backupFiles() } catch (e: Exception) { null } ?: (0 to 0L)

    /** Save encrypted backup: the "save as" dialog, then the backup streamed into the chosen file. */
    fun saveBackup(withFiles: Boolean) =
        startExport(if (withFiles) Export.BACKUP else Export.LEAN_BACKUP, com.vulti.engine.BackupText.fileName(), "application/octet-stream")

    /** Export passwords as CSV, after its warning. */
    fun exportCsv() = startExport(Export.CSV, com.vulti.engine.BackupText.csvName(), "text/csv")

    private fun startExport(kind: Export, name: String, mime: String) {
        val u = ui ?: return
        if (vault == null || exportBusy) return
        pendingExport = kind
        exportNote = null
        inSystemDialog = true
        if (!u.exportFile(name, mime)) { inSystemDialog = false; pendingExport = null }
    }

    private fun writeExport(kind: Export, uri: Uri) {
        val v = vault ?: return
        exportBusy = true
        data()
        io.execute {
            val note = try {
                // A CSV has no line of its own (null): "CSV saved" with Delete CSV follows.
                (app.contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("no stream")).use { out ->
                    if (kind == Export.CSV) { out.write(v.loginsCsv()); null }
                    else v.writeBackup(out, kind == Export.BACKUP).let { m ->
                        // Any saved backup: the reminder waits for the next change, and 7 days.
                        try { v.slot.setBackedUp(v.contents.entries, System.currentTimeMillis() / 1000) } catch (e: Exception) {
                            Log.w(TAG, "backup mark: ${e::class.java.simpleName}")
                        }
                        "Backup saved." + if (m.missing > 0) " ${if (m.missing == 1) "1 file is" else "${m.missing} files are"} not on this device yet and not in it." else ""
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "export: ${e::class.java.simpleName}")
                // A half-written file is no use; take it away again.
                try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (_: Exception) {}
                "Not saved. " + com.vulti.engine.BackupText.describe(e)
            }
            onMain {
                exportBusy = false
                if (vault !== v) return@onMain
                if (kind == Export.CSV && note == null) savedCsv = uri else exportNote = note
                // One-device setup: a backup saved on Back up your vault goes on to Add a second device.
                if (kind != Export.CSV && screen == Screen.KeepBackup && note?.startsWith("Backup saved") == true) backupStepDone()
                data()
            }
        }
    }

    /** "Delete CSV" after the export (or Keep: [delete] false). */
    fun doneWithCsv(delete: Boolean) {
        val uri = savedCsv ?: return
        savedCsv = null
        if (!delete) { exportNote = "Delete the CSV when you are done with it."; data(); return }
        io.execute {
            val gone = try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (e: Exception) { false }
            onMain { exportNote = if (gone) "The CSV is deleted." else "Could not delete the CSV. Delete it in Files."; data() }
        }
    }

    // ------------------------------------------------------------- import (APP-UI.md "Importing passwords")

    /** The picker is up for Import Passwords. */
    private var importing = false
    /** The CSV planned for import, and what the page shows of it. */
    private class PlannedImport(val uri: Uri, val plan: com.vulti.engine.ImportPlan?, val view: ImportView)
    @Volatile private var planned: PlannedImport? = null

    /** What the import page shows; null when it is not open. */
    fun importView(): ImportView? = planned?.view

    /** "+", Import Passwords: the system picker, then the import page. */
    fun pickPasswords() {
        val u = ui ?: return
        if (vault == null) return
        importing = true
        inSystemDialog = true
        if (!u.pickFile()) { inSystemDialog = false; importing = false }
    }

    private fun importFrom(uri: Uri) {
        val v = vault ?: return
        val existing = v.contents.entries
        io.execute {
            val r = app.contentResolver
            val name = try {
                r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
            } catch (e: Exception) { null }?.takeIf { it.isNotBlank() } ?: "Passwords.csv"
            val result = try {
                val max = com.vulti.engine.PasswordImport.MAX_BYTES
                // Read at most one byte more than allowed: plan() refuses a larger file.
                val bytes = r.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream(64 * 1024)
                    val buf = ByteArray(64 * 1024)
                    while (out.size() <= max) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                    out.toByteArray()
                } ?: throw IllegalStateException("no stream")
                val plan = com.vulti.engine.PasswordImport.plan(bytes, existing)
                PlannedImport(uri, plan, ImportView(name, plan.entries.size, plan.duplicates, plan.repeated, plan.unusable,
                    plan.entries.map { it.host to it.username }))
            } catch (e: com.vulti.engine.ImportException) {
                PlannedImport(uri, null, ImportView(name, error = e.message))
            } catch (e: Exception) {
                Log.w(TAG, "import: ${e::class.java.simpleName}")
                PlannedImport(uri, null, ImportView(name, error = "That file could not be read."))
            }
            onMain { if (vault === v) { planned = result; if (screen == Screen.ImportPage) data() else push(Screen.ImportPage) } }
        }
    }

    /** Import: every new login in one save, minus any that reached the vault since the page opened. */
    fun confirmImport() {
        val v = vault ?: return
        val p = planned ?: return
        val plan = p.plan ?: return
        if (p.view.imported != null || p.view.busy) return
        planned = PlannedImport(p.uri, plan, p.view.copy(busy = true))
        data()
        io.execute {
            val done = try {
                val fresh = com.vulti.engine.PasswordImport.notIn(v.contents.entries, plan.entries)
                v.addAll(fresh)
                p.view.copy(imported = fresh.size)
            } catch (e: Exception) {
                Log.w(TAG, "import: ${e::class.java.simpleName}")
                p.view.copy(error = "Not imported.")
            }
            onMain { if (planned?.uri == p.uri) { planned = PlannedImport(p.uri, plan, done); data() } }
        }
    }

    /** After an import: Delete CSV, since it holds every password in plain text. */
    fun discardImportFile() {
        val p = planned ?: return
        if (p.view.imported == null || p.view.discarded) return
        io.execute {
            val gone = try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, p.uri) } catch (e: Exception) { false }
            onMain {
                if (planned?.uri != p.uri) return@onMain
                planned = PlannedImport(p.uri, p.plan, p.view.copy(discarded = gone,
                    error = if (gone) null else "Could not delete the CSV. Delete it in Files."))
                data()
            }
        }
    }

    // ------------------------------------------- import codes (APP-UI.md "Importing one-time codes")

    /** The picker is up for Import Codes. */
    private var importingCodes = false
    /** What the code-import page shows; null when it is not open. On the main thread. */
    @Volatile private var codeImport: com.vulti.app.ui.CodeImportView? = null

    fun codeImportView(): com.vulti.app.ui.CodeImportView? = codeImport

    /** "+", Import Codes: the code-import page, ready to scan or choose a file. */
    fun beginCodeImport() {
        if (vault == null) return
        codeImport = com.vulti.app.ui.CodeImportView()
        push(Screen.CodeImportPage)
    }

    /** A scanned QR or a code read from a picture: gather it (Google transfer codes build up across several). */
    fun scanCode(text: String) {
        if (vault == null) return
        val prev = codeImport ?: com.vulti.app.ui.CodeImportView()
        if (prev.imported != null) return
        val next = com.vulti.engine.CodeImport.scan(prev.gathered, text)
        codeImport = if (next != null) com.vulti.app.ui.CodeImportView(next)
            else com.vulti.app.ui.CodeImportView(prev.gathered, error = "That picture isn't a one-time code.")
        data()
    }

    /** Import Codes: the system picker for an Aegis / 2FAS / otpauth export. */
    fun pickCodeExport() {
        val u = ui ?: return
        if (vault == null) return
        importingCodes = true
        inSystemDialog = true
        if (!u.pickFile()) { inSystemDialog = false; importingCodes = false }
    }

    private fun importCodesFrom(uri: Uri) {
        val v = vault ?: return
        io.execute {
            val view = try {
                val max = com.vulti.engine.PasswordImport.MAX_BYTES
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream(64 * 1024)
                    val buf = ByteArray(64 * 1024)
                    while (out.size() <= max) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                    out.toByteArray()
                } ?: throw IllegalStateException("no stream")
                com.vulti.app.ui.CodeImportView(com.vulti.engine.CodeImport.fromFile(bytes))
            } catch (e: Exception) {
                Log.w(TAG, "code import: ${e::class.java.simpleName}")
                com.vulti.app.ui.CodeImportView(error = e.message ?: "That file could not be read.")
            }
            onMain { if (vault === v) { codeImport = view; if (screen == Screen.CodeImportPage) data() else push(Screen.CodeImportPage) } }
        }
    }

    /** Import: each code onto its login or a new one, in one save. */
    fun confirmCodeImport(choice: Map<Int, String>) {
        val v = vault ?: return
        val cur = codeImport ?: return
        if (cur.imported != null || cur.busy || cur.gathered.codes.isEmpty()) return
        codeImport = com.vulti.app.ui.CodeImportView(cur.gathered, busy = true)
        data()
        io.execute {
            val view = try {
                val actions = com.vulti.engine.CodeImport.resolve(v.contents.entries, cur.gathered.codes, choice)
                if (actions.newLogins.isNotEmpty()) v.addAll(actions.newLogins)
                for ((old, code) in actions.attach) {
                    v.edit(old, old.host, old.username, old.password, old.notes, old.quick, code, old.loginUrl, old.secondFactor)
                }
                com.vulti.app.ui.CodeImportView(cur.gathered, imported = actions.newLogins.size + actions.attach.size)
            } catch (e: Exception) {
                Log.w(TAG, "code import: ${e::class.java.simpleName}")
                com.vulti.app.ui.CodeImportView(cur.gathered, error = "Not imported.")
            }
            onMain { if (vault === v && screen == Screen.CodeImportPage) { codeImport = view; data() } }
        }
    }

    /** Restore from backup: the system picker, then the merge. */
    fun restoreBackup() {
        val u = ui ?: return
        if (vault == null || exportBusy) return
        restoring = true
        exportNote = null
        inSystemDialog = true
        if (!u.pickFile()) { inSystemDialog = false; restoring = false }
    }

    private fun restoreFrom(uri: Uri) {
        val v = vault ?: return
        exportBusy = true
        data()
        io.execute {
            val note = try {
                val r = app.contentResolver.openInputStream(uri)?.use { v.restoreBackup(it.buffered()) } ?: throw IllegalStateException("no stream")
                com.vulti.engine.BackupText.restored(r)
            } catch (e: Exception) {
                Log.w(TAG, "restore: ${e::class.java.simpleName}")
                com.vulti.engine.BackupText.describe(e)
            }
            onMain { exportBusy = false; if (vault === v) { exportNote = note; data() } }
        }
    }

    /** Where to write the decrypted copy (null: cancelled). This is the only way a file leaves the app. */
    fun exported(uri: Uri?) {
        inSystemDialog = false
        keyPng?.let { png ->
            keyPng = null
            if (uri != null) io.execute {
                try { app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(png) } ?: throw IllegalStateException("no stream") }
                catch (e: Exception) {
                    Log.w(TAG, "key image: ${e::class.java.simpleName}")
                    try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (_: Exception) {}
                }
            }
            return
        }
        pendingExport?.let { kind -> pendingExport = null; if (uri != null) writeExport(kind, uri); return }
        exportDrop?.let { id -> exportDrop = null; if (uri != null) writeDrop(id, uri); return }
        exportShared?.let { ref ->
            exportShared = null
            if (uri != null) io.execute {
                try {
                    val bytes = quick.openSharedFile(ref) ?: throw IllegalStateException("not here")
                    app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IllegalStateException("no stream")
                } catch (e: Exception) {
                    Log.w(TAG, "export: ${e::class.java.simpleName}")
                    try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (_: Exception) {}
                }
            }
            return
        }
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
        if (vault != null && quick.isDirty && u != null) io.execute {
            // Without the key first: only a new site needs the fingerprint.
            try { quick.rebuildIfApproved() } catch (_: Exception) {}
            onMain {
                if (!quick.needsApproval) { lock(wait = false); return@onMain }
                u.authenticate("Update quick access") { ok ->
                    if (!ok) { lock(wait = false); return@authenticate }
                    quick.approved()
                    io.execute {
                        try { quick.rebuildIfApproved() } catch (_: Exception) {}
                        onMain { lock(wait = false) }
                    }
                }
            }
        } else lock(wait = false)
    }

    /**
     * [wait] false (going to the background, auto-lock): the vault leaves the
     * screen at once and locks on a thread of its own, since locking waits
     * for a sync that may be writing a big vault (an ANR on the main thread).
     * Flows that open the same slot again next keep the default and wait.
     */
    fun lock(wait: Boolean = true) {
        engine?.cancel()
        link?.bye()
        if (vault != null) auto { it.setUnlocked(null) }
        autoLinks.clear()
        vault?.let { v -> if (wait) { awaitLock(); v.lock() } else locking = kotlin.concurrent.thread(name = "vulti-lock") { v.lock() } }
        quick.locked()
        quickDeclined = false
        vault = null
        derived = null; hasOwnCache = null
        health.clear()
        healthReport = null
        link = null
        emergency?.destroy()
        emergency = null
        decoyOnly = false
        sharedOnly = false
        OpenLetter.letter = null
        filesMode = false
        fileFolder = ""
        emptyFolders = emptySet()
        withMeOnly = false
        sharedSites = null
        saveToMain = false
        held = emptySet()
        exportId = null
        pendingExport = null; restoring = false; exportNote = null; savedCsv = null
        importing = false; planned = null
        inSystemDialog = false
        dropPreview()
        picked = null
        main.removeCallbacks(autoLock)
        refreshFacts()
        home()
    }

    // ------------------------------------------------------------- auto-lock

    var autoLockMinutes: Int
        get() = prefs.getInt("auto_lock", 5)
        set(v) { prefs.edit().putInt("auto_lock", v).apply(); touch() }

    /** Idle that long: locks, unless in the middle of a pair, share or sync ([midFlow]; then it looks again in 30 s). */
    private val autoLock = object : Runnable {
        override fun run() {
            if (vault == null) return
            if (midFlow()) main.postDelayed(this, 30_000L) else lock(wait = false)
        }
    }

    /** Any user interaction restarts the idle timer. */
    fun touch() {
        main.removeCallbacks(autoLock)
        if (vault != null) main.postDelayed(autoLock, autoLockMinutes * 60_000L)
    }

    /** The app went to the background: phones lock, unlock attempts stop, Get results clear. */
    fun onBackground() {
        // In the middle of a pair, a share or a sync (APP-UI.md "Screen stays on"): leaving the app, to paste
        // a code in another one say, neither locks nor cancels it. Only auto-lock does, once it is over.
        if (midFlow()) return
        if (vault != null) { if (!inSystemDialog) lock(wait = false); return }
        when (screen) {
            Screen.Scan, Screen.KeyOpen -> cancel()
            Screen.VaultName, is Screen.NoVault, is Screen.Result, is Screen.OpenKey, is Screen.OpenPicture -> home() // nothing with a vault name or a key stays up
            // The key goes with the screen, except while Save to Files' "save as" dialog is in front.
            is Screen.EmergencyKeyCode, is Screen.KeyPicture, is Screen.CheckKey, is Screen.CheckPassphrase, Screen.AddVault ->
                if (inSystemDialog) inSystemDialog = false else home()
            is Screen.Home, is Screen.Unsynced -> { stack.clear(); show(Screen.Home()) }
            is Screen.Inbox -> if (vault == null && !inSystemDialog) { stack.clear(); show(Screen.Home()) }
            else -> {}
        }
    }

    // ------------------------------------------------------------ locked home

    /**
     * Saves made while locked that have not joined their vault yet: the
     * label above the Get field. A count only, read without any key.
     */
    @Volatile var unsyncedCount = 0
        private set

    /**
     * Counts them again: when the home screen is shown, when the app comes to
     * the front (AutoFill may have saved), and after anything that takes
     * saves in or delivers them.
     */
    fun refreshUnsynced() = io.execute {
        if (vault == null) refreshFacts() // AutoFill or a share may have changed them while away
        val n = try { vaults.unsyncedCount() } catch (e: Exception) { 0 }
        // What the other devices changed since this one last had the vault (SPEC.md 6.26); none while unlocked.
        val news = if (vault != null) 0 else try { vaults.newsShown() } catch (e: Exception) { 0 }
        if (n != unsyncedCount || news != newsCount) { unsyncedCount = n; newsCount = news; data() }
        refreshDrops()
    }

    /** "2 changes from your other devices" on the locked home: counted by an unlocked device of the vault. */
    @Volatile var newsCount = 0

    /**
     * A tap on "changes from your other devices": one user check, then the
     * list. With no list here (an earlier version told the count), the unlock.
     */
    fun openNews() {
        val u = ui ?: return
        if (vault != null) return
        // No list here (the count came from an earlier version, or records came with no list yet):
        // nothing to open, so the tap does nothing, and never starts an unlock nobody asked for.
        if (try { vaults.newsNotes().isEmpty() && vaults.newsUses().isEmpty() } catch (e: Exception) { true }) return
        u.authenticate("Show changes from your other devices") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    val list = quick.news()
                    onMain { if (screen is Screen.Home) push(Screen.Unsynced(UnsyncedList(emptyList(), 0), list)) }
                } catch (e: Exception) {
                    Log.w(TAG, "news: ${e::class.java.simpleName}")
                }
            }
        }
    }

    /** A tap on the label: one user check, then the list. */
    fun openUnsynced() {
        val u = ui ?: return
        if (vault != null) return
        u.authenticate("Show unsynced changes") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    val list = quick.unsynced()
                    onMain { if (screen is Screen.Home) push(Screen.Unsynced(list)) }
                } catch (e: Exception) {
                    Log.w(TAG, "unsynced: ${e::class.java.simpleName}")
                }
            }
        }
    }

    // ------------------------------------------------------------- inbox and drops (APP-PROTOCOL.md "Drops")

    /** The vault's drops, and on a member's phone the drops with the owner; none while the decoy vault is open. */
    private fun dropHubs(): List<DropHub> {
        if (vault?.isDecoy == true) return emptyList()
        return try {
            listOfNotNull(if (hasOwnVault()) vaults.drops else null, if (vaults.isMember()) vaults.memberDrops else null)
        } catch (e: Exception) { emptyList() }.onEach { h ->
            if (watched.add(h)) h.listeners.add { refreshDrops(); onMain { if (screen is Screen.Inbox) reloadInbox() } }
        }
    }
    private val watched = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.IdentityHashMap<DropHub, Boolean>()))

    /** Drops from other devices that are listed here: the number on the Inbox button, with the unsynced changes. */
    @Volatile var dropCount = 0
        private set
    @Volatile var dropStates: Map<String, com.vulti.app.ui.DropState> = emptyMap()
        private set
    /** The tickets the Inbox opened, by drop id; they last as long as its screen. */
    private var inboxTickets: Map<String, Pair<uniffi.vulti_ffi.DropTicket, DropHub>> = emptyMap()
    private var exportDrop: String? = null
    @Volatile private var dropTicking = false

    private fun refreshDrops() {
        val hubs = dropHubs()
        val all = hubs.flatMap { h -> h.store.all().map { it to h } }
        val states = all.associate { (d, h) ->
            d.id to com.vulti.app.ui.DropState(d.have, h.isTaking(d.id), if (d.have) 1f else h.store.progress(d.id).toFloat(), h.isFar(d.id))
        }
        val n = all.count { !it.first.mine }
        if (n != dropCount || states != dropStates) { dropCount = n; dropStates = states; data() }
        // While one is being taken, its progress is read again.
        if (states.values.any { it.taking && !it.have } && !dropTicking) {
            dropTicking = true
            kotlin.concurrent.thread(name = "vulti-drop-progress", isDaemon = true) {
                try { Thread.sleep(400) } catch (_: InterruptedException) {}
                dropTicking = false
                refreshDrops()
            }
        }
    }

    /** The Inbox button, locked or unlocked: one user check, then what waits for the vault and the drops. */
    fun openInbox() {
        val u = ui ?: return
        val from = screen
        if (from !is Screen.Home && from != Screen.VaultList) return
        u.authenticate("Open your Inbox") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    val (list, files) = quick.inbox(dropHubs())
                    onMain {
                        if (screen !== from) return@onMain
                        val tickets = files.associate { (t, h) -> t.file.blob to (t to h) }
                        push(inboxScreen(if (vault != null) UnsyncedList(emptyList(), 0) else list, tickets))
                        inboxTickets = tickets
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "inbox: ${e::class.java.simpleName}")
                }
            }
        }
    }

    private fun inboxScreen(list: UnsyncedList, tickets: Map<String, Pair<uniffi.vulti_ffi.DropTicket, DropHub>>): Screen.Inbox {
        val files = tickets.values.filter { (t, h) -> h.store.get(t.file.blob) != null }.sortedByDescending { it.first.at }
            .map { (t, _) -> com.vulti.app.ui.InboxFile(t.file.blob, t.file.name, t.file.mime, t.file.size.toLong(), t.from, t.at.toLong() * 1000) }
        val members = try { vault?.sharedState()?.members.orEmpty().associate { it.id to it.name } } catch (e: Exception) { emptyMap() }
        val owner = try { vaults.membership()?.from } catch (e: Exception) { null }
        val sent = dropHubs().flatMap { h ->
            h.store.all().filter { it.mine }.map { d ->
                com.vulti.app.ui.InboxSent(d.id, d.size, d.at * 1000,
                    if (d.with.isNotEmpty()) members[d.with] ?: "a member" else if (h === vaults.memberDrops) owner ?: "the owner" else "")
            }
        }.sortedByDescending { it.atMs }
        return Screen.Inbox(list, files, sent, canDrop())
    }

    /** A drop came, went or completed while the Inbox is shown: its rows are read again (no new ticket is opened). */
    private fun reloadInbox() {
        val s = screen as? Screen.Inbox ?: return
        val tickets = inboxTickets
        io.execute {
            val next = inboxScreen(s.list, tickets)
            onMain { if (screen === s) { screen = next; inboxTickets = tickets; onChange?.invoke(false) } }
        }
    }

    fun dropGet(id: String) {
        val (_, hub) = inboxTickets[id] ?: return
        io.execute { hub.take(id); refreshDrops() }
    }

    /** Delete: a drop from another device goes from this phone; one made here goes from every device. */
    fun dropDelete(id: String) {
        val known = inboxTickets[id]?.second
        io.execute { (known ?: dropHubs().firstOrNull { it.store.get(id) != null })?.delete(id) }
    }

    /** Save: the system "save as" dialog, prefilled with the file's name. */
    fun dropExport(id: String) {
        val u = ui ?: return
        val (t, hub) = inboxTickets[id] ?: return
        if (hub.store.get(id)?.have != true) return
        exportDrop = id
        inSystemDialog = true
        if (!u.exportFile(t.file.name, t.file.mime.ifEmpty { "application/octet-stream" })) { inSystemDialog = false; exportDrop = null }
    }

    /** The drop's file, a chunk at a time, into the place the user chose. */
    private fun writeDrop(id: String, uri: Uri) {
        val (t, hub) = inboxTickets[id] ?: return
        io.execute {
            try {
                app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    for (i in 0 until uniffi.vulti_ffi.fileChunkCount(t.file.size).toLong()) {
                        out.write(hub.store.plain(t, i) ?: throw IllegalStateException("not here"))
                    }
                } ?: throw IllegalStateException("no stream")
            } catch (e: Exception) {
                Log.w(TAG, "drop export: ${e::class.java.simpleName}")
                try { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } catch (_: Exception) {}
            }
        }
    }

    /**
     * A drop that is here becomes a file in the vault: unlocked at once,
     * locked as a locked save after one user check. Then the drop is deleted.
     */
    fun dropToVault(id: String) {
        val u = ui ?: return
        val (t, hub) = inboxTickets[id] ?: return
        if (hub.store.get(id)?.have != true || t.file.size > maxFileSize()) return
        val read = {
            val out = java.io.ByteArrayOutputStream()
            for (i in 0 until uniffi.vulti_ffi.fileChunkCount(t.file.size).toLong()) out.write(hub.store.plain(t, i)!!)
            out.toByteArray()
        }
        val v = vault
        if (v != null) {
            io.execute {
                try { v.addFile("", t.file.name, t.file.mime, read(), "", ""); hub.delete(id) }
                catch (e: Exception) { Log.w(TAG, "drop to vault: ${e::class.java.simpleName}") }
            }
            return
        }
        if (!hasOwnVault()) return
        u.authenticate("Add ${t.file.name}") { ok ->
            if (!ok) return@authenticate
            io.execute {
                try { quick.saveLockedFile(t.file.name, t.file.mime, read()); hub.delete(id); updateReminder(); refreshUnsynced() }
                catch (e: Exception) { Log.w(TAG, "drop to vault: ${e::class.java.simpleName}") }
            }
        }
    }

    private fun dropOwnKey(): ByteArray? = try { QuickKey.publicKey() } catch (e: Exception) { null }

    /** Whether there is a device to drop to: the Inbox offers "Drop clipboard". */
    fun canDrop(): Boolean = dropTargets().isNotEmpty()

    /** The clipboard's text, dropped like a file to the first target: "Link" for one web address, else "Text". */
    fun dropClipboard(text: String) {
        val t = text.trim()
        val target = dropTargets().firstOrNull() ?: return
        if (t.isEmpty() || screen !is Screen.Inbox) return
        val link = !t.any { it.isWhitespace() } && (t.startsWith("https://") || t.startsWith("http://")) && t.length > 10
        val unlocked = vault
        io.execute {
            try {
                val own = dropOwnKey()
                val bytes = t.toByteArray()
                val name = if (link) "Link" else "Text"
                val mime = if (link) "text/uri-list" else "text/plain"
                when {
                    target.owner -> vaults.memberDrops!!.drop(bytes, name, mime, deviceName, own)
                    target.member.isNotEmpty() -> {
                        val m = unlocked!!.sharedState().members.first { it.id == target.member }
                        unlocked.dropHub()!!.dropTo(m.id, m.key, bytes.inputStream(), name, mime, deviceName)
                    }
                    else -> vaults.drops!!.drop(bytes, name, mime, deviceName, own)
                }
            } catch (e: Exception) {
                Log.w(TAG, "drop clipboard: ${e::class.java.simpleName}")
            }
        }
    }

    /** Copy on a drop that is another device's clipboard: its text, to [copy] on the main thread. */
    fun dropCopy(id: String, copy: (String) -> Unit) {
        val (t, hub) = inboxTickets[id] ?: return
        if (hub.store.get(id)?.have != true || t.file.size > 256uL * 1024uL) return
        io.execute {
            try {
                val out = java.io.ByteArrayOutputStream()
                for (i in 0 until uniffi.vulti_ffi.fileChunkCount(t.file.size).toLong()) out.write(hub.store.plain(t, i)!!)
                val text = String(out.toByteArray(), Charsets.UTF_8)
                onMain { copy(text) }
            } catch (e: Exception) {
                Log.w(TAG, "drop copy: ${e::class.java.simpleName}")
            }
        }
    }

    /** Whom a file can be dropped to from here, now. */
    private fun dropTargets(): List<com.vulti.app.ui.DropTarget> {
        if (vault?.isDecoy == true) return emptyList()
        val own = dropOwnKey()
        val out = ArrayList<com.vulti.app.ui.DropTarget>()
        try {
            if (hasOwnVault() && vaults.drops?.hasPeers(own) == true) out += com.vulti.app.ui.DropTarget("my other devices")
            vault?.takeIf { it.dropHub() != null }?.sharedState()?.members.orEmpty().filter { it.kind == "phone" }
                .forEach { out += com.vulti.app.ui.DropTarget(it.name, member = it.id) }
            if (vaults.isMember() && vaults.memberDrops?.hasPeers(own) == true) {
                out += com.vulti.app.ui.DropTarget(vaults.membership()?.from ?: "the owner", owner = true)
            }
        } catch (e: Exception) {}
        return out
    }

    /** Files another app shared, copied into the app's cache at once (the permission to read them ends with the share). */
    private class Spooled(val name: String, val mime: String, val file: java.io.File, val size: Long)
    private var incoming: List<Spooled> = emptyList()

    private fun clearIncoming() {
        val old = incoming
        incoming = emptyList()
        if (old.isNotEmpty()) io.execute { old.forEach { it.file.delete() } }
    }

    private fun spoolIncoming(uris: List<Uri>, targets: List<com.vulti.app.ui.DropTarget>) {
        val r = app.contentResolver
        val dir = java.io.File(app.cacheDir, "incoming").apply { deleteRecursively(); mkdirs() }
        val max = uniffi.vulti_ffi.maxChunkedFileSize().toLong()
        val read = uris.take(SHARE_LIMIT).mapIndexedNotNull { i, uri ->
            val name = try {
                r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) } else null
                }
            } catch (e: Exception) { null }?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
            val f = java.io.File(dir, "$i")
            try {
                var total = 0L
                r.openInputStream(uri)?.use { input ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (total <= max) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                } ?: throw IllegalStateException("no stream")
                if (total > max) { f.delete(); null } else Spooled(name, r.getType(uri) ?: "", f, total)
            } catch (e: Exception) { Log.w(TAG, "shared: ${e::class.java.simpleName}"); f.delete(); null }
        }
        onMain {
            if (read.isEmpty()) return@onMain
            val base = if (vault != null) Screen.VaultList else Screen.Home()
            stack.clear(); stack.addLast(base)
            showNow(Screen.Incoming(read.map { it.name }, read.sumOf { it.size }, hasOwnVault() && read.all { it.size <= maxFileSize().toLong() }, targets))
            incoming = read
        }
    }

    /** "Save to vault" on files another app shared: as before there was a choice. */
    fun incomingSave() {
        val files = incoming
        incoming = emptyList()
        if (files.isEmpty() || screen !is Screen.Incoming) return
        io.execute {
            val read = files.mapNotNull { f -> try { Picked(f.name, f.mime, f.file.readBytes()) } catch (e: Exception) { null }.also { f.file.delete() } }
            onMain {
                if (vault == null && hasOwnVault() && ui != null) { saveSharedLocked(read, null); return@onMain }
                sharedFiles = read
                sharedTooLarge = null
                if (vault != null) offerShared() else { stack.clear(); show(Screen.Home()) }
            }
        }
    }

    /** "Drop to ...": each file is sealed into a drop, outside the vault, and leaves this phone once another device has it. */
    fun incomingDrop(target: com.vulti.app.ui.DropTarget) {
        val files = incoming
        incoming = emptyList()
        if (files.isEmpty() || screen !is Screen.Incoming) return
        val unlocked = vault
        stack.clear()
        show(if (unlocked != null) Screen.VaultList else Screen.Home(note = "Dropping…"))
        io.execute {
            var done = 0
            val own = dropOwnKey()
            for (f in files) {
                try {
                    f.file.inputStream().use { input ->
                        when {
                            target.owner -> vaults.memberDrops!!.drop(input, f.name, f.mime, deviceName, own)
                            target.member.isNotEmpty() -> {
                                val m = unlocked!!.sharedState().members.first { it.id == target.member }
                                unlocked.dropHub()!!.dropTo(m.id, m.key, input, f.name, f.mime, deviceName)
                            }
                            else -> vaults.drops!!.drop(input, f.name, f.mime, deviceName, own)
                        }
                    }
                    done++
                } catch (e: Exception) {
                    Log.w(TAG, "drop: ${e::class.java.simpleName}")
                }
                f.file.delete()
            }
            refreshDrops()
            val note = when {
                done == 0 -> "Not dropped"
                done == 1 -> "Dropped to ${target.label}. It leaves this phone once it is taken."
                else -> "$done files dropped to ${target.label}. They leave this phone once they are taken."
            }
            onMain { if (vault == null && screen is Screen.Home) show(Screen.Home(note = note)) }
        }
    }

    /** [decoy]: Get held, searching what the decoy vault shows ([QuickTier.findDecoy]). */
    fun get(site: String, decoy: Boolean = false) {
        val host = getQuery(site)
        if (host == null) { show(Screen.Home(notFound = site.trim())); return }
        // Refused before the user check: too many lookups lately.
        val wait = quick.waitSeconds()
        if (wait > 0) { show(Screen.Home(note = tooManyTries(wait))); return }
        val u = ui ?: return
        u.authenticate("Get $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            getting = true
            data()
            io.execute {
                val result = try {
                    if (decoy) quick.findDecoy(host) else quick.find(host)
                } catch (e: NotApprovedException) {
                    null
                } catch (e: Exception) {
                    Log.w(TAG, "get: ${e::class.java.simpleName}")
                    null
                }
                onMain {
                    getting = false
                    if (result == null) show(Screen.Result(false, "Not approved"))
                    else if (result.isEmpty()) show(Screen.Home(notFound = host))
                    else {
                        // A code's piece goes when its card shows (pickedLogin): with several logins, the one picked.
                        show(Screen.Home(found = Found(host, result)))
                    }
                }
            }
        }
    }

    // --------------------------------------------- codes need two devices

    /** A piece another device sent after its Get, by site and username; in memory only, for [PIECE_MS]. */
    private class Piece(val piece: Totp, val atMs: Long)
    private val pieces = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Piece>()

    /**
     * A locked Get's login card shown: this device's piece of its code goes
     * to the vault's other devices that are here now. [sent] (on main): true
     * if one was there.
     */
    /**
     * Autofill filled [site] from [found]: each login's piece of its code
     * goes to the vault's other devices, as after a Get (SPEC.md 6.23), and
     * a single login counts as used (Recent).
     */
    fun filled(site: String, found: List<Credential>) {
        val host = siteToHost(site) ?: return
        val withPieces = found.filter { (it.totp?.piece?.toInt() ?: 0) != 0 }.take(MAX_FILL_PIECES)
        if (withPieces.isNotEmpty()) auto { a -> withPieces.forEach { a.sendCodePiece(host, it.username, it.totp!!) } }
        found.singleOrNull()?.let { usedLogin(host, it.username) }
    }

    fun pickedLogin(login: FoundLogin, sent: (Boolean) -> Unit) {
        val piece = login.totp?.takeIf { !login.shared && it.piece.toInt() != 0 } ?: return
        auto { a -> val ok = a.sendCodePiece(login.site, login.username, piece); onMain { sent(ok) } }
    }

    // ------------------------------------------------ a member's ask for a code (SPEC.md 6.30)

    /** Open asks from members, by id; in memory only. */
    private val asksHere = java.util.concurrent.ConcurrentHashMap<String, MemberAsk>()
    /** Asks this device approved by sending its piece: another device of the vault sends the code; not shown here again. */
    private val askSent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The home screen or the list turns to [ask]; a form or a QR session is not interrupted. */
    private fun askFirst(ask: MemberAsk) = onMain {
        val now = screen
        if (now is Screen.Home || now == Screen.VaultList || (now is Screen.CodeAsk && now.code == null) ||
            (now is Screen.MemberAsk && (now.ask.id == ask.id || now.status != null))) {
            stack.clear(); stack.addLast(base())
            showNow(Screen.MemberAsk(ask, second = autoSync.askPiece(ask.id) != null))
        }
    }

    /**
     * Send code: this device's approval, then the code (unlocked: the vault's;
     * locked: this device's piece joined with one another device sent), or,
     * locked with no other piece yet, this device's piece to the vault's
     * other devices, one of which then sends the code.
     */
    fun sendAskCode(id: String) {
        val ask = asksHere[id] ?: return home()
        val u = ui ?: return
        u.authenticate("Send ${ask.member} the code for ${ask.host}") { ok ->
            if (!ok) return@authenticate
            val v = vault
            if (v != null && !v.isDecoy) {
                val t = v.contents.entries.firstOrNull {
                    !it.deleted && it.username == ask.username && it.totp != null && siteKey(it.host) == siteKey(ask.host)
                }?.totp
                io.execute { answered(ask, t?.let { autoSync.giveCodeOf(id, it) }) }
                return@authenticate
            }
            quick.approved()
            io.execute {
                val theirs = autoSync.askPiece(id)
                if (theirs != null) {
                    val t = try { quick.codeWith(ask.host, ask.username, theirs) } catch (e: Exception) { null }
                    answered(ask, t?.let { autoSync.giveCodeOf(id, it) })
                    return@execute
                }
                val mine = try { quick.lookup(ask.host).firstOrNull { it.username == ask.username && it.totp?.secret?.isNotEmpty() == true }?.totp } catch (e: Exception) { null }
                when {
                    mine == null -> answered(ask, null)
                    mine.piece.toInt() == 0 -> answered(ask, autoSync.giveCodeOf(id, mine)) // kept on one device: whole here
                    else -> {
                        val sent = autoSync.sendAskPiece(id, mine)
                        if (sent) askSent.add(id)
                        onMain { show(Screen.MemberAsk(ask, status = if (sent) "Approve on your other device too."
                            else "No other device of yours is reachable. Open Vulti on one, then try again.")) }
                    }
                }
            }
        }
    }

    /** [sent]: the code given to the member, shown with "Code sent"; null: none here. */
    private fun answered(ask: MemberAsk, sent: com.vulti.engine.GivenCode?) {
        if (sent != null) asksHere.remove(ask.id)
        onMain { show(Screen.MemberAsk(ask, status = if (sent != null) "Code sent to ${ask.member}." else "No code here for this login.", code = sent)) }
    }

    fun declineAsk(id: String) {
        asksHere.remove(id)
        auto { it.declineAsk(id) }
        home()
    }

    /** A member: ask the owner's devices for [host] / [username]'s code; null when this device is not a member. */
    fun askOwnerCode(host: String, username: String): String? = try { autoSync.askCode(host, username) } catch (e: Exception) { null }

    /** A member's ask and its answer now. */
    fun myAsk(id: String): MyAsk? = try { autoSync.myAsk(id) } catch (e: Exception) { null }

    /** "<site> 2FA", Show code: this device's approval, then the code from both pieces. */
    fun showCode(host: String, username: String) {
        val p = pieces[host to username]?.takeIf { System.currentTimeMillis() - it.atMs < PIECE_MS }
        if (p == null) { show(Screen.CodeAsk(host, username, failed = true)); return }
        val cvv = p.piece.fixed
        val u = ui ?: return
        u.authenticate("Show the code for $host") { ok ->
            if (!ok) return@authenticate
            val v = vault
            // Unlocked: the vault itself has the whole code.
            if (v != null && !v.isDecoy) {
                val t = if (cvv) v.contents.entries.firstOrNull {
                    val i = it.item
                    !it.deleted && i != null && i.kind == "card" && i.fields["cardholder"].orEmpty().trim() == username &&
                        (i.title.trim().ifEmpty { "Card" }) == host
                }?.item?.fields?.get("cvv")?.let { totpFixedValue(it) }
                else v.contents.entries.firstOrNull {
                    !it.deleted && it.username == username && it.totp != null && siteKey(it.host) == siteKey(host)
                }?.totp
                pieces.remove(host to username)
                show(Screen.CodeAsk(host, username, code = t, failed = t == null, cvv = cvv))
                return@authenticate
            }
            quick.approved()
            io.execute {
                val t = try { quick.codeWith(host, username, p.piece) } catch (e: Exception) { null }
                pieces.remove(host to username)
                show(Screen.CodeAsk(host, username, code = t, failed = t == null, cvv = cvv))
            }
        }
    }

    fun openAddLocked(site: String = "", username: String = "", password: String = "",
                      edit: Boolean = false, totp: Totp? = null, notes: String = "", shared: Boolean = false,
                      loginPage: String = "") {
        stack.clear()
        stack.addLast(Screen.Home())
        show(Screen.AddLocked(site, username, password, edit, totp, notes, shared, loginPage))
    }

    /**
     * Locked Add: into the main vault's inbox plus this device's quick store.
     * One approval. [toShared]: Add's "Save to" choice on a device with its
     * own vault and shared logins (null: its own vault if it has one). An
     * Edit goes where the login came from. [loginPage]: a new login's
     * Login page field; an Edit never changes the login page.
     */
    fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?,
                   loginPage: String, error: (String) -> Unit) {
        val host = siteToHost(site) ?: return error("Not a site")
        val page = normalizeLoginUrl(loginPage, host)
        if (password.isEmpty()) return error("Password needed")
        val form = screen as? Screen.AddLocked
        val edit = form?.edit == true
        val shared = if (edit) form.shared else (toShared ?: !hasOwnVault())
        // Into the shared logins: the save goes to their owner.
        val owner = if (shared) sharedBy() else null
        val u = ui ?: return
        u.authenticate("Save $host") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    // An Edit names what it changes: approving it sets only those (SPEC.md 6.20).
                    if (edit) quick.saveLocked(host, username, password, form.totp, notes, editOf = form.username, toShared = shared,
                        keepsPassword = password == form.password,
                        changes = listOfNotNull("password".takeIf { password != form.password },
                            "username".takeIf { username != form.username }, "notes".takeIf { notes != form.notes }).ifEmpty { listOf("password") })
                    else quick.saveLocked(host, username, password, notes = notes, toShared = shared, loginUrl = page)
                    // A member's saves reach the owner with its next scan of the owner's code.
                    val note = if (owner != null) "Saved. Scan $owner's code to send it."
                        else if (edit) "Saved. Approve it at next unlock." else "Saved. Joins the vault at next unlock."
                    updateReminder()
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

    /** Edit on a shared note Get found (SPEC.md 6.11): the note form, locked; Save goes to the owner. */
    fun openEditSharedNote(c: FoundLogin) {
        if (!c.shared || c.id.isEmpty() || c.item?.kind != "note") return
        stack.clear()
        stack.addLast(Screen.Home())
        show(Screen.EditSharedNote(c.id, c.site, c.notes))
    }

    /**
     * Save on a shared note's Edit: sealed for the owner, who reviews it
     * (SPEC.md 6.11). Only what changed is named. One approval.
     */
    fun saveSharedNote(title: String, text: String, error: (String) -> Unit) {
        val form = screen as? Screen.EditSharedNote ?: return
        val changes = listOfNotNull("title".takeIf { title.trim() != form.title.trim() }, "notes".takeIf { text != form.text })
        if (changes.isEmpty()) { stack.clear(); show(Screen.Home()); return }
        if (title.isBlank() && text.isBlank()) return error("Nothing to save")
        val owner = sharedBy() ?: "the owner"
        val u = ui ?: return
        u.authenticate("Save ${title.trim().ifEmpty { "note" }}") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    quick.saveLockedNoteEdit(form.id, title, text, changes)
                    updateReminder()
                    onMain { stack.clear(); show(Screen.Home(note = "Saved. Scan $owner's code to send it.")) }
                } catch (e: Exception) {
                    Log.w(TAG, "shared note save: ${e::class.java.simpleName}")
                    onMain { error("Not saved") }
                }
            }
        }
    }

    /** The locked home's "+", Card / ID / Wi-Fi / Secure note / SSH key: the item form, locked. */
    fun openAddItemLocked(kind: String) {
        if (com.vulti.engine.Items.kind(kind) == null || !hasOwnVault()) return
        stack.clear()
        stack.addLast(Screen.Home())
        show(Screen.AddItemLocked(kind))
    }

    /**
     * Locked Add of an item: into the main vault's inbox, as a new entry at
     * the next unlock or automatic sync. One approval, as for a locked login
     * Add; the quick store is not touched. A card's or ID's [photos] are
     * cleaned as an unlocked save's are and join the vault with it.
     */
    fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit,
                       photos: List<com.vulti.app.ui.ScanPhoto> = emptyList()) {
        if (!com.vulti.engine.Items.canSave(title, fields, notes)) return error("Nothing to save")
        val name = title.trim().ifEmpty { com.vulti.engine.Items.kind(kind)?.name ?: "item" }
        val u = ui ?: return
        u.authenticate("Save $name") { ok ->
            if (!ok) return@authenticate
            quick.approved()
            io.execute {
                try {
                    val clean = photos.mapNotNull { p ->
                        try { PhotoPrep.clean(p.jpeg, p.rotation, exif = false) } catch (e: Exception) { Log.w(TAG, "photo: ${e::class.java.simpleName}"); null }
                    }
                    quick.saveLockedItem(kind, title, fields, notes, clean)
                    updateReminder()
                    val ask = sharedBy() == null && Reminder.shouldAsk(app)
                    onMain { stack.clear(); show(Screen.Home(note = "Saved. Joins the vault at next unlock.")); if (ask) ui?.askNotifications() }
                } catch (e: Exception) {
                    Log.w(TAG, "locked item save: ${e::class.java.simpleName}")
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

    /**
     * A browser's save request (from the autofill service), or New login
     * from the share sheet: the Add flow, prefilled. [loginPage]: the
     * address shared to Vulti, for the form's Login page field.
     */
    fun openSave(site: String, username: String, password: String, loginPage: String = "") {
        when {
            vault != null -> {
                stack.clear(); stack.addLast(Screen.VaultList)
                show(Screen.Edit(null, site, username, password, loginPage = loginPage))
                saveToMain = vault?.isDecoy == true
            }
            hasMain() -> openAddLocked(site, username, password, loginPage = loginPage)
            else -> {} // locked saves need a main vault
        }
    }


    // --------------------------------------------------------------- settings

    // What Settings shows about the unlocked vault. All of it is gone at lock.
    val vaultName: String? get() = vault?.slot?.name
    private val deviceId: Int? get() = vault?.slot?.state?.deviceId

    /** The vault's devices: name and when each last synced (as recorded in the vault). */
    fun devices(): List<DeviceRow> {
        val v = vault ?: return emptyList()
        val me = deviceId
        val names = v.slot.state?.names.orEmpty()
        // The vault's devices: two in a two-device vault.
        val ids = v.slot.state?.roster?.keys?.sorted()?.takeIf { it.isNotEmpty() } ?: (1..3).toList()
        return ids.map { id ->
            val seen = v.contents.devices.firstOrNull { it.id.toInt() == id }
            DeviceRow(id, seen?.name ?: names[id] ?: if (id == me) deviceName else "Device $id",
                seen?.syncedAt?.toLong()?.times(1000), id == me)
        }
    }
    /** Settings, Activity: what happened, newest first, and on which device. Gone at lock. */
    fun activity(): List<ActivityRow> {
        val v = vault ?: return emptyList()
        val names = devices().associate { it.id to it.name }
        val events = v.contents.activity
        // Read at every render: the lines are made once per change of the events or the device names.
        activityMemo?.let { (ev, n, rows) -> if (ev === events && n == names) return rows }
        return events.map { e ->
            ActivityRow(e.id, activityLine(e), names[e.device.toInt()] ?: "Device ${e.device}", e.at.toLong() * 1000)
        }.also { activityMemo = Triple(events, names, it) }
    }
    private var activityMemo: Triple<List<*>, Map<Int, String>, List<ActivityRow>>? = null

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
            updateReminder()
            auto { it.refresh() }
            vaultsChanged()
            sharedByCache = null
            onMain { home() }
        }
    }

    fun entries(): List<Entry> = vault?.contents?.entries ?: emptyList()

    companion object {
        /** At most this many files from one share. */
        const val SHARE_LIMIT = 20
        const val STALE_KEY = "This key no longer opens the vault"
        /** How long another device's piece of a code waits for Show code. */
        const val PIECE_MS = com.vulti.engine.CODE_KEEP_MS
        /** At most this many logins' pieces go out for one fill. */
        const val MAX_FILL_PIECES = 3
        /** At most this many codes' pieces go out after one Get. */

        @Volatile private var instance: Controller? = null
        fun get(context: Context): Controller =
            instance ?: synchronized(this) { instance ?: Controller(context).also { instance = it } }
    }
}
