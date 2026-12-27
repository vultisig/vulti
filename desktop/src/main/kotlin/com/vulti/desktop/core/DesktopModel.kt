// The desktop app's state machine between the screens and the engine, in
// the Mac's role (docs/APP-UI.md; apple/Shared/UI/AppModel.swift): setup,
// unlock and Add device in every role (host or guest), Rename vault, files, locked Get and Add, password import, the browser
// extension's host, and Sharing: the owner (phones by the share code, other
// accounts here through the shared folder) and a member through the folder
// or by a scanned share code (apple/Shared/UI/SharingModel.swift).
//
// Threads: every state change happens on one model thread ("vulti-model"),
// like a UI main thread. User checks and the key operations right after them
// run on the auth thread, one at a time (an approval is good for one key
// operation, so a check and its operation must not interleave with another's).
// Protocol runs, which wait on other devices, run on the worker thread;
// vault edits, the quick store and files on the io thread.
//
// Flows: every flow (unlock, scan, setup, rename, Add device, Get) gets an
// id when it starts; Cancel, Lock and a new flow move the id on, and the late
// results of an older flow are dropped (AppModel.begin / show(_:_:)).
//
// Automatic sync (docs/APP-PROTOCOL.md "Automatic sync (no QR)"): the
// desktop takes the Mac's role. It hosts whenever its vault is unlocked,
// window shown or not, and is a guest whenever it has a main vault or a
// membership, for as long as the app runs. A QR session comes first: every
// engine run, setup and rename pauses it. Its links show like the unlock's
// link (status line, this computer's sync record in the vault); a locked
// device's saves and a member's update need nothing from the person here.
//
// The daily reminder (Reminder.kt): checked at launch, every minute, after
// anything that changes the inbox, and when `Vulti --remind` hands over.
//
// Secrets: a vault name exists only on the screens that need it and with the
// unlocked vault; it is never logged or saved, and nothing is ever logged but
// an exception's class. Whether the open vault is the decoy is known only to
// VaultSession.isDecoy; no state differs by it (see deleteVault and saveEntry
// for the two places that act on it).
package com.vulti.desktop.core

import com.vulti.engine.trn
import com.vulti.engine.say
import com.vulti.desktop.platform.Platform
import com.vulti.engine.AutoSync
import com.vulti.engine.AutoSyncListener
import com.vulti.engine.Engine
import com.vulti.engine.ImportException
import com.vulti.engine.PasswordImport
import com.vulti.engine.FileTree
import com.vulti.engine.withoutWww
import com.vulti.engine.EngineListener
import com.vulti.engine.GetThrottle
import com.vulti.engine.GetThrottledException
import com.vulti.engine.Kind
import com.vulti.engine.Link
import com.vulti.engine.Fetching
import com.vulti.engine.LinkListener
import com.vulti.engine.Located
import com.vulti.engine.Membership
import com.vulti.engine.NotApprovedException
import com.vulti.engine.Outcome
import com.vulti.engine.Preview
import com.vulti.engine.QuickTier
import com.vulti.engine.Sort
import com.vulti.engine.Stage
import com.vulti.engine.VaultSession
import com.vulti.engine.Vaults
import com.vulti.engine.fullSite
import com.vulti.engine.getQuery
import com.vulti.engine.hasFiles
import com.vulti.engine.previewOf
import com.vulti.engine.readScan
import com.vulti.engine.siteToHost
import com.vulti.engine.tooManyTries
import com.vulti.engine.visibleEntries
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.sharedDigest
import uniffi.vulti_ffi.memberShare
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.VaultContents
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.maxFileSize
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.normalizeVaultName
import uniffi.vulti_ffi.parseOtpauth
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import com.vulti.engine.tr

/**
 * The app's state ([state]) and everything the screens can ask for
 * ([DesktopActions]). Make one per process, call [start], and [close] at exit.
 */
class DesktopModel(
    private val platform: Platform,
    private val config: ModelConfig = ModelConfig(),
) : DesktopActions, AutoCloseable {
    private val log = Logger.getLogger("vulti")

    private fun named(name: String) = ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } }
    private val main = Executors.newSingleThreadScheduledExecutor(named("vulti-model"))
    /**
     * Every task handed to a thread below runs in the vault that was acting
     * when it was handed over ([acting] on its thread is that one, whatever
     * comes to the front meanwhile); and a task of the user-check thread,
     * with everything it hands on, holds the front until it has run
     * ([checks], [atRest]). The model thread and the timers are not pinned:
     * they read what is acting now.
     */
    private val pin = com.vulti.engine.HomePin({ addingHome ?: homes.front }, { checks.addAndGet(it) })
    private val auth = pin.executor(Executors.newSingleThreadExecutor(named("vulti-auth")), flows = true)
    private val worker = pin.executor(Executors.newSingleThreadExecutor(named("vulti-worker")))
    private val io = pin.executor(Executors.newSingleThreadExecutor(named("vulti-io")))
    /** Hiding the picture key in a picture: seconds, so not on [io]. */
    private val pictures = pin.executor(Executors.newSingleThreadExecutor(named("vulti-picture")))
    private val timers: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(named("vulti-timer"))

    private val prefs = Prefs(platform.dataDir.resolve("settings.json"))
    /** The Get limit: one for the computer, whatever homes it has. */
    private val getThrottle = GetThrottle(load = { prefs.string("get") }, save = { prefs.set("get", it) }, clock = BootClock::seconds)
    private val homeFiles = DesktopHomes(platform.dataDir.resolve("store"))
    /**
     * This computer's homes (docs/APP-PROTOCOL.md "Homes"): one or two, each
     * with its vault, decoy, inbox and quick tier. Made first: it moves a
     * computer from before homes in, before anything else reads storage.
     */
    internal val homes = com.vulti.engine.Homes(homeFiles, platform.deviceKey) { v ->
        // The approval lasts a little less than the key's window, so the model never asks the key outside it.
        QuickTier(v, platform.deviceKey, config.keyWindowMs - 1_000, throttle = getThrottle,
            // A device package from automatic sync is sealed to the device key's public half; the next Get opens it.
            publicKey = { platform.deviceKey.publicKey }).also { q -> q.ownName = { platform.deviceName } }
    }
    /** The home (+) made, while its run lasts: what a computer with no vault runs, runs in it. */
    @Volatile private var addingHome: com.vulti.engine.Home? = null
    /** The home everything here acts on: the new one during a (+) run, else the one in front. */
    private val acting: com.vulti.engine.Home get() = pin.pinned ?: addingHome ?: homes.front
    /** Vault slots are derived with the device key, so always right after an approval. */
    internal val vaults: Vaults get() = acting.vaults
    private val quick: QuickTier get() = acting.quick
    /** The colour picker is up after a second vault was added. */
    private var pickingColour = false
    /** What waits in the other vault's Inbox: the badge on its logo. */
    @Volatile private var otherInbox = 0

    private val _state = MutableStateFlow(UiState())
    /** Everything the window shows. */
    val state: StateFlow<UiState> = _state.asStateFlow()
    private val _camera = MutableStateFlow<BufferedImage?>(null)
    /** The camera's latest frame while [Screen.Scan] has one; null otherwise. */
    val cameraFrames: StateFlow<BufferedImage?> = _camera.asStateFlow()

    // ---- model-thread state; vault and link are also read by io and auth
    private var screen: Screen = Screen.Loading
    private val stack = ArrayDeque<Screen>()

    init {
        // A session opened, ended or was named: the Inbox's "Connection" lines follow.
        com.vulti.engine.Connections.listeners.add { onMain { publish() } }
    }
    @Volatile private var vault: VaultSession? = null
    @Volatile private var link: Link? = null
    @Volatile private var hasMain = false
    private var query = ""
    private var sort = Sort.NAME
    private var kind = Kind.ALL
    private var pill = Pill.ALL
    /** The list shows its Files side, the file explorer (else Passwords). Back to Passwords at lock. */
    private var filesMode = false
    /** The folder the explorer shows ("" for the top). */
    private var fileFolder = ""
    /**
     * Folders made here that hold no file yet: in memory only, gone at lock,
     * so no folder name outlives the vault it was made in (the decoy never
     * sees the real vault's). A folder reaches the others with its first file.
     */
    private var emptyFolders: Set<String> = emptySet()
    @Volatile private var held: Set<String> = emptySet()
    private var preview: FilePreview? = null
        set(v) { val old = field; field = v; if (old !== v) (old as? FilePreview.Pdf)?.pages?.close() }
    private var help: Help? = null
    private var importSheet: ImportSheet? = null
    private var codeImportSheet: CodeImportSheet? = null
    private var error: String? = null
    private var formError: String? = null
    private var raise = 0
    private var browsers: List<BrowserRow> = emptyList()
    private var wifi: com.vulti.desktop.platform.WifiJoin? = null
    private var joinLine: String? = null
    private var joining = false
    /** The setup or Add device run's joins ([UiState.join]); gone with its flow. */
    private var join: com.vulti.engine.JoinProgress? = null
    private var keyStorage: String? = null
    private var keyProblem: String? = null
    private var userCheckProblem: String? = null
    /** The reason of the user check now open (polkit cannot show it, so the window does). */
    private var asking: String? = null
    /** A locked Get is looking up (UiState.getting). */
    private var getting = false
    /** Read by generatePassword from the UI's thread. */
    @Volatile private var genStyle = GenStyle()
    /** A vault of this computer's own (beside any shared logins); kept by [anyVault]. */
    @Volatile private var ownVault = false
    @Volatile private var saveToShared = false

    // ---- sharing
    /** The folder shared between this computer's accounts; null where the system has none. */
    private val folder: SharedFolder? = platform.sharedDir?.let { SharedFolder(it, platform.accounts) }
    /** This account as a member through the folder (or one that may become one). */
    private val folderMembers = java.util.concurrent.ConcurrentHashMap<com.vulti.engine.Home, FolderMember>()
    /** The shared logins go to the home in front, beside its vault. */
    private val folderMember: FolderMember? get() = folder?.let { f -> acting.let { h -> folderMembers.getOrPut(h) { FolderMember(f, h.vaults, h.quick) } } }
    /** The unlocked vault's side of the folder; one per unlock. */
    @Volatile private var folderOwner: FolderOwner? = null
    /** This computer's membership while it is a member (model thread). */
    @Volatile private var membership: Membership? = null
    /** The acting home's `member/` holds anything: Delete vault says the shared logins go too. Read with [membership]. */
    @Volatile private var sharedContent = false
    /** The acting home's vault was saved by a (+) join and never opened here: its locked home offers "Remove this vault". */
    @Volatile private var unopened = false
    private var offers: List<SharedFolder.Offer> = emptyList()
    /** Offers put off with Not now, until the app starts again. */
    private val putOff = mutableSetOf<String>()
    private var shareAccounts: List<AccountRow> = emptyList()
    /** The engine of the running flow: Share / Don't and the guest's approval go to it. */
    @Volatile private var engine: Engine? = null
    /** "Shared by" on packages for other accounts, and this account's card: the account's full name. */
    private val accountName: String by lazy {
        (try { platform.accounts.name(platform.accounts.currentUid) } catch (e: Exception) { null })?.takeIf { it.isNotBlank() } ?: platform.deviceName
    }

    /**
     * Two-device setup: the emergency key's share (id 4), from setup to the
     * end of the key screens (Save your emergency key, the key, the check).
     * SECRET, memory only; dropped by [show] when those screens go, and at lock.
     */
    @Volatile private var emergencyShare: uniffi.vulti_ffi.KeyShare? = null
    /**
     * Two-device setup, guest: the engine's check against the new vault's
     * slot (held by the vault, unlocked here with the key's share); null on
     * the host, which checks with [KeyFlag]. Closed with [emergencyShare].
     */
    private var keyCheck: com.vulti.engine.KeyCheck? = null
    /** The key as last shown (back from the check). Memory only, with [emergencyShare]. */
    private var keyShown: Screen.KeyShown? = null
    /**
     * The picture key whose picture is being chosen or shown: a two-device
     * setup's (null from an older host), or an export's hosted here. Memory
     * only, gone with the key screens.
     */
    @Volatile private var hiddenKey: uniffi.vulti_ffi.HiddenPicture? = null
    /**
     * [hiddenKey] after it was dropped here for a picture made elsewhere,
     * while [pictureLink] is open: the link holds the same key, privately, to
     * check the pictures that come. No new picture from it; destroyed once
     * the link is closed.
     */
    private var spentKey: uniffi.vulti_ffi.HiddenPicture? = null
    /**
     * The picture on every device (APP-PROTOCOL.md): the connections a
     * `done` with `picture_key` left open, while the key screens last.
     * Closed with them (the host's closes every connection, a guest's its own).
     */
    private var pictureLink: KeyLink? = null
    /** `picture_made` went (or is going) out from here: once per [pictureLink]. */
    private var pictureMadeSent = java.util.concurrent.atomic.AtomicBoolean(false)
    /** A picture was made here (`hide` returned) in these key screens: a `picture_made` from elsewhere leaves it be. */
    private var pictureMadeHere = false
    /** [pictureLink]'s run: setup (else an export), and the export's host (a guest's "Make it on <host>"). */
    private var pictureSetup = false
    private var pictureHostName: String? = null
    /**
     * [pictureLink] is an export guest's: its picture choice has Cancel, and
     * its run ends with the check only if the picture is made here (in a
     * two-device vault, with the engine's [keyCheck]).
     */
    private var pictureExportGuest = false
    /** A `picture_made` that came while a picture was being hidden here: applied if that hide makes none. */
    private var madeWhileHiding: String? = null
    /** "Picture key made on <device>" as shown: Back from the check returns to it. */
    private var madeElsewhere: Screen.PictureMade? = null
    /** The check read a QR: its text, until its passphrase is typed. Memory only. */
    private var checkQr: String? = null

    /** The name typed on Unlock when it found no vault at all: Create vault uses it. Memory only, gone with [Screen.NoVault]. */
    @Volatile private var noVaultName: String? = null
    /** The file picked for the Add form. Plaintext, in memory only while the form is up. */
    private class Picked(val name: String, val mime: String, val bytes: ByteArray)
    private var picked: Picked? = null
    /** An otpauth:// code that arrived while locked. Memory only. */
    private var pendingCode: Totp? = null
    /** A browser's Save waits for the form on screen to be saved (true) or closed (false). */
    private var browserAnswer: CompletableFuture<Boolean>? = null
    /** The form from a browser is up while the decoy vault is unlocked: Save also goes to the main vault's inbox. */
    private var saveToMain = false

    // ---- flows
    @Volatile private var flow = 0
    /** Stops the running flow's protocol run (Engine.cancel, GuestHost.cancel). */
    @Volatile private var cancelRun: (() -> Unit)? = null
    @Volatile private var lastActivity = 0L

    private var bridge: BrowserBridge? = null
    private var agentServer: AgentServer? = null
    private var agentRelay: String? = null
    private var agentAsk: AgentAsk? = null
    private var agentAnswer: CompletableFuture<AgentChoice?>? = null
    private var agentGrant: AgentRotations.Grant? = null

    /**
     * The local agent's rotations (SPEC.md 6.22): an MCP client through
     * `vulti-relay mcp` asks; the user answers on the access sheet; the
     * extension fills through the browser bridge.
     */
    internal val agent = AgentRotations(session = { vault }, approve = ::askAgent, clock = config.clock, changed = { g -> onMain { agentGrant = g; publish() } })

    /** Shows the access sheet (bringing the window forward) and waits for the answer, up to five minutes. */
    private fun askAgent(ask: AgentAsk): AgentChoice? {
        val f = CompletableFuture<AgentChoice?>()
        onMain { agentAnswer?.complete(null); agentAsk = ask; agentAnswer = f; raise++; publish() }
        return try { f.get(5, TimeUnit.MINUTES) } catch (e: Exception) { null } finally {
            onMain { if (agentAnswer === f) { agentAsk = null; agentAnswer = null; publish() } }
        }
    }

    override fun answerAgent(ids: Set<String>, minutes: Int) = onMain {
        val f = agentAnswer ?: return@onMain
        agentAsk = null; agentAnswer = null; publish()
        prefs.set("agentMinutes", minutes)
        f.complete(AgentChoice(ids, minutes))
    }

    override fun declineAgent() = onMain {
        val f = agentAnswer ?: return@onMain
        agentAsk = null; agentAnswer = null; publish()
        f.complete(null)
    }

    override fun endAgent() { io.execute { agent.end() } }
    private var sessionLock: AutoCloseable? = null
    private var idleTimer: ScheduledFuture<*>? = null
    private var cameraThread: Thread? = null
    @Volatile private var closed = false

    // ---- automatic sync
    /** Every AutoSync call, in order, off the model thread (the identity key may be slow the first time). */
    private val autoExec = pin.executor(Executors.newSingleThreadExecutor(named("vulti-auto")))
    /** Links automatic sync made while this vault is unlocked (the unlock's own is [link]). */
    private val autoLinks = java.util.concurrent.CopyOnWriteArrayList<Link>()
    /** A vault is being deleted: its sync ends first, and what was kept for its home goes (the other vault's stays). */
    private val homesLeaving: Boolean = run {
        homes.leaving.add { going ->
            try { autoSync.end(going.map { it.vaults }) } catch (e: Exception) { warn("auto end", e) }
            val gone = going.map { it.number }.toSet()
            forgetBrowser(going); askHome.values.removeIf { it in gone }
            onMain {
                asksHere.keys.removeIf { it.first in gone }; askSent.removeIf { it.first in gone }
                if (memberAsk?.ask?.home in gone) memberAsk = null
                if (codePiece?.home in gone) { codePiece = null; codeAsk = null }
                if (codeAsk?.home in gone) codeAsk = null
                if (scanWaiting?.home in gone) scanWaiting = null
                publish()
            }
        }
        true
    }

    private val autoSync: AutoSync by lazy {
        AutoSync(platform.identityKey, { homes.all.map { it.vaults } }, config.syncAdvertiser(), config.syncBrowser(), platform.deviceName, autoListener,
            config.engine, deviceKey = { platform.deviceKey.publicKey }, front = { (pin.pinned ?: homes.front).vaults }).also { a -> a.log = { log.fine("auto: $it") } }
    }
    /** Automatic sync and the unlocked vault, for the engine's own calls (Ask first's Allow, End access) and the tests. */
    internal val auto: AutoSync get() = autoSync
    internal val unlockedVault: VaultSession? get() = vault
    /** The daily reminder is showing (this process showed it). */
    @Volatile private var reminderShown = false

    // ---- password health (docs/APP-UI.md "Password health"): memory only, unlocked only
    private val health = com.vulti.engine.Health(config.breachFetch)
    /** The breach check's fetches, one at a time, away from everything else. */
    private val healthIo = pin.executor(Executors.newSingleThreadExecutor(named("vulti-health")))
    /** The list's row, the page and the detail's flags; null while locked. */
    @Volatile private var healthReport: uniffi.vulti_ffi.PasswordHealth? = null

    // ---- backup and export (docs/APP-UI.md "Settings", Backup and export)
    private var exportBusy = false
    private var exportNote: String? = null
    private var csvSaved: Path? = null

    // ---- opening with the emergency key (docs/APP-UI.md "Opening with the emergency key")
    /** Opened with the emergency key: its share, for Add device, until the vault locks. SECRET, memory only. */
    @Volatile private var emergency: uniffi.vulti_ffi.KeyShare? = null
    /** Scan read a key's QR: its text, until Open or Cancel. Memory only. */
    private var openKeyText: String? = null
    /** Open picture… read a key picture: the key, until Open or Cancel. Memory only. */
    private var openKeyPicture: uniffi.vulti_ffi.EmergencyKey? = null
    /** The Add device running now uses the emergency key / adds to a two-device vault (its result line). */
    @Volatile private var addingWithKey = false
    @Volatile private var addingToTwo = false
    @Volatile private var addingToOne = false

    // ---- one-device vaults (SPEC.md 6.27; APP-UI.md "Adding a vault", One device)
    /** Which one-device key screen is up. */
    private var oneStep: OneStep? = null
    /**
     * Export emergency key, host: the line for the device (or two) that did not say it saved its
     * new key share (the engine's `notConfirmed`); null: every device did. The key screens show
     * the key as usual, with this line under their title.
     */
    private var keyUnconfirmed: String? = null
    /** One-device setup (or Restore on a new device): made, not saved until the code and the key are checked. SECRET, memory only. */
    private var alone: com.vulti.engine.AloneSetup? = null
    /** Make a new code and key: the new share and keys, in memory until both are checked. */
    private var newKeys: com.vulti.engine.NewKeys? = null
    /** Restore on a new device, before the vault opens: the name, the key it was typed for, the backup chosen. */
    private class RestoreRead(val name: String, val first: uniffi.vulti_ffi.EmergencyKey, val firstPicture: Boolean) {
        var file: Path? = null
        var head: ByteArray? = null
    }
    private var restoreRead: RestoreRead? = null
    /** Restore on a new device, until the vault opens: the backup (its files follow) and how many files it holds. */
    private var restoreFile: Pair<Path, Int>? = null
    /** The open vault is a one-device vault (its share says so). */
    @Volatile private var openOne = false
    /** Not now on the backup line: hidden until the next unlock. */
    private var backupLater = false
    /** The last automatic backup was not written. In memory: cleared by the next one that is, a new folder, or Stop. */
    private var autoBackupFailed = false
    /** One write at a time, on a thread of its own: a backup with files is long, and edits do not wait for it. */
    private val backupIo = pin.executor(Executors.newSingleThreadExecutor(named("vulti-backup")))
    private var autoBackupWriting = false
    /** A change came during a write: one more follows it. */
    private var autoBackupAgain = false
    private var autoBackupTimer: ScheduledFuture<*>? = null
    /** Locked: the main vault's roster has one device (Unlock opens with the key). */
    @Volatile private var mainOne = false

    // ------------------------------------------------------------------ start

    /**
     * Loads what the locked home needs (slots, the main vault, the device
     * key), registers and serves the browser host, and hooks the session
     * lock and the idle timer. The intro sheet opens by itself the first time.
     */
    fun start() {
        io.execute {
            // Every home: its slots and fillers.
            homes.all.forEach { h -> try { h.vaults.ensureSlots() } catch (e: Exception) { warn("slots", e) } }
            // An earlier version kept what was shared in place of the account's own vault.
            try { homes.all.forEach { it.vaults.moveMembershipAside() } } catch (e: Exception) { warn("member", e) }
            val main = anyVault()
            val (storage, problem) = try {
                platform.deviceKey.unavailableReason?.let { null to it } ?: (platform.deviceKey.protection.label to null)
            } catch (e: Exception) {
                null to tr("This device cannot keep a device key")
            }
            val checkProblem = try {
                platform.userCheck.unavailableReason()
            } catch (e: Exception) {
                tr("This computer cannot confirm it is you")
            }
            val style = GenStyle(prefs.int("generator.words", 3).coerceIn(2, 5),
                prefs.bool("generator.digits", true), prefs.bool("generator.special", true))
            saveToShared = prefs.bool("saveTo.shared", false)
            onMain {
                hasMain = main
                keyStorage = storage
                keyProblem = problem
                userCheckProblem = checkProblem
                genStyle = style
                if (!prefs.bool("help.intro")) { prefs.set("help.intro", true); help = Help.INTRO }
                show(Screen.Home())
            }
        }
        sessionLock = platform.onSessionLock { onMain { sessionLocked() } }
        idleTimer = timers.scheduleWithFixedDelay({ onMain { checkIdle() } }, config.idleCheckMs, config.idleCheckMs, TimeUnit.MILLISECONDS)
        if (config.browserBridge) io.execute { startBrowser() }
        checkWifi()
        // iroh beside tailcat (on trial): the switch as it was left, before the first connection.
        if (config.engine.tailcat) IrohTrial.start(prefs)
        // This computer's tailcat address, learned once in the background, so the first code can carry it.
        if (config.engine.tailcat) io.execute { try { vaults.tailcat()?.prewarm() } catch (e: Exception) { warn("tailcat", e) } }
        io.execute { refreshSharing() }
        // Automatic sync for as long as the app runs: a guest now, a host once unlocked.
        auto { it.start() }
        // The reminder: a launch after 10:00 catches up today's, then every minute.
        io.execute { checkReminder() }
        timers.scheduleWithFixedDelay({ io.execute { checkReminder() } }, config.reminderCheckMs, config.reminderCheckMs, TimeUnit.MILLISECONDS)
    }

    private fun startBrowser() {
        val relay = config.relay()
        if (config.registerBrowsers && relay != null) {
            val rows = try {
                platform.registerBrowserHost(relay, EXTENSION_ID).map { BrowserRow(it.name, it.installed, it.note) }
            } catch (e: Exception) {
                warn("browser host", e)
                emptyList()
            }
            onMain { browsers = rows; publish() }
        }
        // LinkageError too: the dev platform's libc lookup fails that way on Windows, which has no uid.
        val uid = try { platform.accounts.currentUid } catch (e: Exception) { null } catch (e: LinkageError) { null }
        val b = BrowserBridge(platform.browserSocket, PeerCheck(uid, relay), browserActions)
        try {
            b.start()
            bridge = b
        } catch (e: Exception) {
            warn("browser socket", e)
        }
        // The agent's MCP server beside it (SPEC.md 6.22): `vulti-relay mcp` connects here.
        val s = AgentServer(platform.browserSocket.resolveSibling("agent.sock"), PeerCheck(uid, relay), agent)
        try {
            s.start()
            agentServer = s
            if (relay != null) onMain { agentRelay = relay.toString(); publish() }
        } catch (e: Exception) {
            warn("agent socket", e)
        }
    }

    /** Locks, stops serving the browser and every thread. */
    override fun close() {
        if (closed) return
        closed = true
        val done = CompletableFuture<Unit>()
        main.execute { try { closeVault(); stopFlow() } finally { done.complete(Unit) } }
        try { done.get(5, TimeUnit.SECONDS) } catch (_: Exception) {}
        // Every automatic session ends with `bye`, and nothing advertises.
        try { autoExec.execute { try { autoSync.stop() } catch (e: Exception) { warn("auto", e) } } } catch (_: Exception) {}
        autoExec.shutdown()
        try { autoExec.awaitTermination(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        bridge?.close()
        agentServer?.close()
        sessionLock?.close()
        idleTimer?.cancel(false)
        stopCamera()
        listOf(main, auth, worker, io, pictures, timers, healthIo, backupIo).forEach { it.shutdownNow() }
    }

    /** A second launch of the app: bring the window forward, and take its otpauth:// argument if any. */
    fun raise(args: List<String> = emptyList()) = onMain {
        // The systemd timer's `Vulti --remind` while this one runs: the reminder, not the window.
        if (REMIND_ARG in args) { io.execute { checkReminder() }; return@onMain }
        raise++
        publish()
        cameToFront()
        args.firstOrNull { it.lowercase().startsWith("otpauth://") }?.let { receiveOtpauth(it) }
    }

    // ------------------------------------------------------------ plumbing

    private fun onMain(body: () -> Unit) {
        if (closed && Thread.currentThread().name != "vulti-model") return
        // What a pinned task goes on with here is still that vault's ([pin]); from anywhere else, the vault acting when it runs.
        val at = pin.pinned
        try {
            main.execute {
                try { if (at != null) pin.within(at, flowing = false) { body() } else body() } catch (e: Exception) { warn("model", e) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /** The class only: a message could carry a vault name or a site. */
    private fun warn(what: String, e: Throwable) = log.warning("$what: ${e::class.java.simpleName}")

    /** Nothing shared, and nothing known to be shareable. */
    private val NOT_SHARING = com.vulti.engine.Sharing.View(emptyMap(), emptySet(), null)

    /** [publish]'s passkeys shown with their login, and the contents they were made from. */
    private var passkeysMemo: Pair<VaultContents, com.vulti.engine.PasskeyFolds>? = null

    /** [publish]'s sharing view and the contents it was made from. */
    private var sharingMemo: Pair<VaultContents, com.vulti.engine.Sharing.View>? = null

    /** The window shows the vault in front (or being added), also when a task pinned to the one in front before ends here. */
    private fun publish() = pin.within(null) { publishFront() }

    private fun publishFront() {
        val v = vault
        val contents = v?.contents ?: VaultContents(emptyList(), emptyList(), 0u, 0u)
        val decoyIds = v?.decoyIds() ?: emptySet()
        val entries = contents.entries
        val shared = v?.let { try { it.sharedState() } catch (e: Exception) { null } }
        // What members get, the kinds' switches and counts, and which entries can be shared: once per contents.
        val sharing = if (v == null || shared == null) NOT_SHARING else sharingMemo?.takeIf { it.first === contents }?.second
            ?: (try { com.vulti.engine.Sharing.view(contents.shared, entries) } catch (e: Exception) { NOT_SHARING }).also { sharingMemo = contents to it }
        val sharedIds = sharing.shared
        // A passkey shown with its login is not a row of its own.
        val passkeys = if (v == null) com.vulti.engine.PasskeyFolds.NONE else passkeysMemo?.takeIf { it.first === contents }?.second
            ?: (try { com.vulti.engine.PasskeyFolds.of(entries) } catch (e: Exception) { com.vulti.engine.PasskeyFolds.plain(entries) }).also { passkeysMemo = contents to it }
        val only = when (pill) { Pill.ALL -> null; Pill.SHARED -> sharedIds; Pill.DECOY -> decoyIds }
        // Files and notes live in the explorer (the Files side); the Passwords
        // side holds everything else. A search there still finds notes.
        val logins = (if (v == null) entries else passkeys.listed).filter { it.file == null && (query.isNotBlank() || !FileTree.isNote(it)) }
        val inPill = if (only == null) logins else logins.filter { it.id in only }
        val folders = if (v != null) FileTree.folders(entries, emptyFolders) else emptySet()
        // The open folder went away (renamed or deleted elsewhere): back to the top.
        if (fileFolder.isNotEmpty() && fileFolder !in folders) fileFolder = ""
        val links = listOfNotNull(link) + autoLinks
        _state.value = UiState(
            screen = screen,
            hasMain = hasMain,
            homes = HomesUi(front = homes.front.number, colour = homes.colour(acting.number),
                inUse = if (addingHome != null) homes.colour(homes.front.number) else null,
                other = if (twoHomes) homes.other?.let { homes.colour(it.number) } else null, otherInbox = otherInbox,
                // (+): one vault here, locked, nothing running.
                canAdd = hasMain && v == null && addingHome == null && homes.canAdd && screen is Screen.Home, picking = pickingColour,
                unopened = unopened && v == null && addingHome == null && screen is Screen.Home,
                unread = homes.stuck, canSetAside = homes.canSetAside),
            unsynced = unsynced,
            news = news,
            unlocked = v != null,
            entries = entries,
            visible = visibleEntries(logins, query, sort, if (kind == Kind.FILES || kind == Kind.NOTES) Kind.ALL else kind, only),
            pending = contents.pending,
            ready = v?.ready ?: true,
            linkedTo = links.firstOrNull { it.linked }?.let { linkName(v, it) },
            linkedBy = links.firstOrNull { it.linked }?.route,
            syncedAtMs = links.maxOfOrNull { it.syncedAtMs } ?: 0,
            // The Inbox is the front vault's: its connections only.
            connections = com.vulti.engine.Connections.now(homes.front.number),
            connectionsWaiting = com.vulti.engine.Connections.waiting(homes.front.number),
            inboxRefs = if (screen is Screen.Inbox) try { vaults.unsyncedRefs(decoy = vault?.isDecoy == true) } catch (e: Exception) { null } else null,
            fetching = links.firstNotNullOfOrNull { l -> l.fetch?.takeIf { l.linked }?.let { Fetching(it.have, it.total, linkName(v, l)) } },
            query = query,
            sort = sort,
            kind = kind,
            kindCounts = Kind.values().associateWith { k -> inPill.count(k::matches) },
            hasFiles = hasFiles(logins),
            filesMode = filesMode,
            fileFolder = fileFolder,
            fileFolders = folders,
            pill = pill,
            sharedIds = sharedIds,
            passkeys = passkeys,
            sharing = sharing,
            memberSharing = shared?.let { s ->
                val id = (screen as? Screen.SharingMember)?.member ?: (screen as? Screen.SharingKind)?.member
                id?.takeIf { m -> s.members.any { it.id == m } }?.let {
                    try { com.vulti.engine.Sharing.view(memberShare(s, it), entries) } catch (e: Exception) { null }
                }
            },
            members = shared?.let { rows(it, entries) } ?: emptyList(),
            shareAccounts = shareAccounts,
            accountSharing = folder != null,
            accountLabel = accountLabel,
            sharedBy = if (v == null) membership?.from else null,
            sharedUpdatedMs = if (v == null && membership != null) prefs.long(memberUpdatedKey(), 0) else 0,
            remindUnsynced = prefs.bool(Reminder.PREF, true),
            irohTrial = if (irohBuilt) !prefs.bool(IrohTrial.OFF) else null,
            irohLines = if (irohBuilt) IrohTrial.lines() else emptyList(),
            offers = if (v == null && membership == null) offers else emptyList(),
            devices = v?.let { devicesOf(it) } ?: emptyList(),
            // The decoy slot never has the flag, and the decoy vault never shows the line.
            // Nor while it was opened with the emergency key (Add device is the way on then).
            keyNotSaved = v != null && !v.isDecoy && emergency == null && KeyFlag.pending(v.slot.state),
            genStyle = genStyle,
            hasOwnVault = ownVault,
            saveToShared = saveToShared,
            decoyIds = decoyIds,
            decoyRetired = v?.decoyRetired() == true,
            recent = v?.recent ?: emptyMap(),
            usedBefore = v?.usedBefore?.toMap() ?: emptyMap(),
            held = held,
            preview = preview,
            agentMinutes = prefs.int("agentMinutes", 60),
            vaultName = v?.slot?.name,
            deviceId = v?.slot?.state?.deviceId,
            keyStorage = keyStorage,
            keyProblem = keyProblem,
            userCheckProblem = userCheckProblem,
            browsers = browsers,
            canJoinWifi = wifi != null,
            agentAsk = agentAsk,
            agentGrant = agentGrant?.let { AgentGrantLine(it.ids.size, it.until) },
            agentRelay = agentRelay,
            joinLine = joinLine,
            joining = joining,
            join = join,
            help = help,
            importSheet = importSheet,
            codeImportSheet = codeImportSheet,
            error = error,
            codeAsk = codeAsk,
            memberAsk = memberAsk,
            // Ask first (SPEC.md 6.33): grants only with the vault open; an ask on a locked computer behind its own user check.
            loginAsk = loginAsk?.takeIf { it.locked == (v == null) },
            lockedAsk = if (v == null && screen is Screen.Home) lockedAsk else null,
            loginGrants = if (v != null && shared?.members?.any { it.agent } == true) try { autoSync.loginGrants() } catch (e: Exception) { emptyList() } else emptyList(),
            botLogins = botLoginsShown(v, shared),
            formError = formError,
            raise = raise,
            asking = asking,
            getting = getting,
            health = if (v != null) healthReport else null,
            breachCheck = prefs.bool(BREACH_CHECK, false),
            breachIncomplete = v != null && prefs.bool(BREACH_CHECK, false) && health.incomplete,
            // Only while their page shows: the activity's device names, and a look at every file's blob.
            activity = if (v != null && screen == Screen.Activity) activityRows(v) else emptyList(),
            backupFiles = if (v != null && screen == Screen.Backup) try { v.backupFiles() } catch (e: Exception) { 0 to 0L } else 0 to 0L,
            exportBusy = exportBusy,
            exportNote = exportNote,
            csvSaved = csvSaved,
            docs = docs,
            openedWithKey = v != null && emergency != null,
            oneDevice = v != null && openOne,
            sharedHere = sharedContent,
            mainOneDevice = v == null && hasMain && mainOne,
            oneStep = oneStep,
            keyUnconfirmed = keyUnconfirmed,
            keyWaiting = pictureLink?.settled == false,
            // An automatic backup that failed asks at once, not after 7 days.
            backupDue = v != null && openOne && !backupLater && (autoBackupFailed || try {
                com.vulti.engine.BackupMark.due(v.slot.state?.backup, entries, System.currentTimeMillis() / 1000)
            } catch (e: Exception) { false }),
            lastBackupAt = if (v != null && openOne) try { v.slot.state?.backup?.at } catch (e: Exception) { null } else null,
            autoBackupFolder = if (v != null && openOne) try { v.slot.state?.autoBackup?.folder } catch (e: Exception) { null } else null,
            autoBackupFailed = v != null && openOne && autoBackupFailed,
            keyPictureOffered = hiddenKey != null || pictureSetup,
        )
    }

    /** Settings, Activity: each event's line, the device it happened on (as named in Settings) and when. */
    private fun activityRows(v: VaultSession): List<ActivityRow> {
        val names = devicesOf(v).associate { it.id to it.name }
        return v.contents.activity.map { e ->
            val text = try { say(com.vulti.engine.activityText(e)) } catch (x: Exception) { e.kind }
            ActivityRow(e.id, text, names[e.device.toInt()] ?: tr("Device {0}", e.device), e.at.toLong() * 1000)
        }
    }

    /**
     * "Linked to <name>": the link's own name, unless automatic sync could
     * only give the role ("Other device": the slot has no name for it, as after a
     * setup in which it sent none); then the name that device recorded in
     * the vault.
     */
    private fun linkName(v: VaultSession?, l: Link): String {
        if (v == null || l.peerId == 0 || l.peerName != com.vulti.engine.roleName(l.peerId)) return l.peerName
        return v.contents.devices.firstOrNull { it.id.toInt() == l.peerId }?.name?.takeIf { it.isNotBlank() } ?: say(l.peerName)
    }

    /** The vault's devices: the name and last sync each recorded in the vault, else the slot's names. */
    private fun devicesOf(v: VaultSession): List<DeviceRow> {
        val state = v.slot.state
        val me = state?.deviceId
        val names = state?.names.orEmpty()
        // Two in a two-device vault (and after a recovery, until the third is added).
        val ids = state?.let { s -> try { s.devices() } catch (e: Exception) { null } }?.takeIf { it.isNotEmpty() } ?: (1..3).toList()
        return ids.map { id ->
            val seen = v.contents.devices.firstOrNull { it.id.toInt() == id }
            DeviceRow(id, seen?.name ?: names[id] ?: if (id == me) platform.deviceName else tr("Device {0}", id),
                seen?.syncedAt?.toLong()?.times(1000), id == me)
        }
    }

    /** On a bot's page and its Always available list: the logins it gets. */
    private fun botLoginsShown(v: VaultSession?, shared: uniffi.vulti_ffi.SharedState?): List<com.vulti.engine.BotLogin> {
        val id = when (val s = screen) { is Screen.SharingMember -> s.member; is Screen.BotAlways -> s.member; else -> return emptyList() }
        if (v == null || shared?.members?.any { it.id == id && it.agent } != true) return emptyList()
        return try { com.vulti.engine.LoginAskWords.botLogins(v.memberLoginsNow(id)) } catch (e: Exception) { warn("bot logins", e); emptyList() }
    }

    /** "Windows account", "Linux account". */
    private val accountLabel: String get() = tr("Share with a {0} account", platform.name.substringBefore(" ("))

    /** The "Shared with" rows: each member's status against what is shared now. */
    private fun rows(state: uniffi.vulti_ffi.SharedState, entries: List<uniffi.vulti_ffi.Entry>): List<SharedRow> {
        return state.members.map { m ->
            val status = when {
                m.synced.isEmpty() -> ShareStatus.NOTHING_YET
                m.synced == sharedDigest(memberShare(state, m.id), entries) -> ShareStatus.UP_TO_DATE
                else -> ShareStatus.UPDATE_WAITING
            }
            SharedRow(m.id, m.name, if (m.kind == "mac") tr("Account here") else if (m.agent) tr("Bot") else tr("Device"), status, m.lastSeen.toLong() * 1000,
                m.own, bot = m.agent, askFirst = m.ask, openIds = m.openIds)
        }
    }

    // ----------------------------------------------------------------- homes
    // docs/APP-PROTOCOL.md "Homes", docs/APP-UI.md "Homes". "Home" is never said to the user.

    private fun memberUpdatedKey() = memberUpdatedKey(acting.number)

    /** Two vaults on this computer. A home (+) made and no vault was saved in yet does not count. */
    private val twoHomes: Boolean get() = homes.two && homes.adding == null

    /** What the screens read about the homes changed, or the home in front did. */
    /** This thread's task is of the home that acts now (or of none in particular). */
    private fun pinLive(): Boolean = pin.pinned.let { it == null || stillActing(it) }

    private fun homeChanged() {
        // Which vault acts was changed on purpose: what this task goes on with is about the one that acts now.
        pin.free()
        forgetBrowser()
        // Of the vault in front only: another's ask goes with it, and this one's shows.
        onMain { nextLockedAsk() }
        // The other vault's: read again for this one ([refreshSharing]).
        unopened = false
        try {
            io.execute {
                val main = anyVault()
                onMain { hasMain = main; publish() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
        refreshUnsynced()
        auto { it.refresh() }
        try { io.execute { refreshSharing() } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /**
     * A click on the other vault's logo: it comes to the front. An open
     * vault locks first, with no question, as Lock does.
     */
    override fun switchHome() = onMain { otherToFront() }

    /** On the main thread. */
    private fun otherToFront() {
        val to = homes.other ?: return
        // Not while anything of the vault in front is in progress: it would go on in the other vault.
        if (!atRest()) return
        stopFlow()
        if (vault != null) closeVault()
        quick.locked()
        homes.bringToFront(to.number)
        homeChanged()
        stack.clear(); show(Screen.Home())
    }

    /**
     * (+), "Add another vault": a second home is made, empty, and what a
     * computer with no vault runs, runs in it: Add vault, or Scan. It is
     * kept only when a vault is saved in it ([enterUnlocked]); anything
     * else removes it ([endAdding]).
     */
    override fun addAnotherVault(scan: Boolean) = onMain {
        if (vault != null || addingHome != null || !homes.canAdd) return@onMain
        // Refused: said, never silent.
        if (checks.get() != 0 || running) { stack.clear(); show(Screen.Home(note = com.vulti.engine.ADD_BUSY)); return@onMain }
        val made = try { homes.addSecond() } catch (e: Exception) {
            // What is left of a deleted vault could not be removed: no new vault is made over it.
            warn("add vault", e); stack.clear(); show(Screen.Home(note = com.vulti.engine.ADD_NOT_CLEARED)); return@onMain
        } ?: return@onMain
        addingHome = made
        // Its colour first: the picker opens at once; Done, or closing it any other way, goes on ([colourPicked]).
        pickingColour = true
        afterColour = scan
        homeChanged()
    }

    /**
     * "Remove this vault", on the locked home of a vault a (+) join saved
     * and that was never opened here (the dialog asked first): that home
     * goes, through the same removal as Delete vault; the other vault
     * stays and comes to the front. Never for a home without its
     * `unopened` file.
     */
    override fun removeUnopened() = onMain {
        if (vault != null || addingHome != null || !atRest()) return@onMain
        val its = homes.front
        io.execute {
            if (!its.vaults.unopened) return@execute
            try { homes.delete(its) } catch (e: Exception) { warn("remove vault", e) }
            pin.free()
            prefs.set(memberUpdatedKey(its.number), null)
            folderMembers.clear()
            auto { it.refresh() }
            checkReminder()
            onMain { unopened = false; homeChanged(); home(); sayLeftover() }
        }
    }

    /** The picker is up for a vault being added: what follows it (true: the scanner; false: Choose your setup). Null: nothing follows. */
    private var afterColour: Boolean? = null

    /**
     * The (+) run ended without opening a vault (Cancel, a failure, back to
     * the home screen): nothing of the new home stays. Unless a vault was
     * saved in it (a share is on disk: Add device ended without opening
     * it, or failed after the save): that home is never removed. It stays,
     * in front, to be unlocked; and when its save was not finished, the
     * line to show is returned.
     */
    private fun endAdding(): String? {
        val a = addingHome ?: return null
        addingHome = null
        try { a.quick.locked() } catch (_: Exception) {}
        folderMembers.remove(a)
        val gone = try { homes.discardNew() } catch (e: Exception) { warn("add vault", e); true }
        if (!gone) hasMain = true
        homeChanged()
        return if (!gone && !a.vaults.hasVault()) com.vulti.engine.SAVE_UNFINISHED else null
    }

    /** A colour for the vault in front: shows at once, on this computer only. Refused when the other vault has it. */
    override fun setColour(colour: String) = onMain {
        try { homes.setColour(acting.number, colour) } catch (e: Exception) { warn("colour", e) }
        publish()
    }

    /** Done on "Pick a colour for this vault", or the picker closed any other way: a vault being added goes on to its setup, in that colour. */
    override fun colourPicked() = onMain {
        pickingColour = false
        val next = afterColour
        afterColour = null
        if (next != null && addingHome != null) { if (next) startScan() else { begin(); stack.clear(); show(Screen.VaultName) } }
        publish()
    }

    /** A protocol run is on the worker thread (between its `qrRunning(true)` and `(false)`): its engine may be saving. */
    @Volatile private var running = false

    private fun show(shown: Screen) {
        var s = shown
        // Back on the locked home with a (+) run that saved no vault: its home goes.
        // (Not while its colour is being picked: the picker is over the locked home, and the setup follows it.
        // And never under a run that has not ended: the home is settled when it has, [qrRunning].)
        if (s is Screen.Home && vault == null && addingHome != null && !pickingColour && !running) endAdding()?.let { s = Screen.Home(note = it) }
        // What belongs to a screen goes with it: a decrypted preview, a picked file, a typed name.
        if (s !is Screen.Preview) preview = null
        if (s !is Screen.AddFile) picked = null
        if (s !is Screen.NoVault) noVaultName = null
        if (s !is Screen.Scan && s !is Screen.TakePhoto) stopCamera()
        joinLine = null
        joining = false
        if (!isKeyScreen(s)) dropKey()
        if (s !is Screen.OpenKey) dropOpenKey()
        // Backup and export's line and "CSV saved" belong to its page.
        if (s != Screen.Backup) { exportNote = null; csvSaved = null }
        val form = screen
        if (browserAnswer != null && s != form && (form is Screen.Edit && form.fromBrowser || form is Screen.AddLocked && form.fromBrowser)) {
            answerBrowser(false)
        }
        if (s !is Screen.Edit) saveToMain = false
        formError = null
        // An entry's detail opened: it goes to the top of Recent (in memory; written with the next save or at lock),
        // and into the vault for its other devices.
        if (s is Screen.Detail && (screen as? Screen.Detail)?.id != s.id) try {
            vault?.let { v -> v.notePreviousUse(s.id); v.noteUsed(s.id); io.execute { try { v.shareRecent() } catch (e: Exception) {} } }
        } catch (e: Exception) {}
        screen = s
        // Whatever led back to the home may have saved, taken in or delivered something.
        if (s is Screen.Home) refreshUnsynced()
        publish()
    }

    /**
     * Saves made while locked that have not joined their vault yet: the
     * label above the Get field. A count only, read without any key
     * (Vaults.unsyncedCount, the same saves the daily reminder counts).
     */
    @Volatile private var unsynced = 0
    /** "2 changes from your other devices" (SPEC.md 6.26): counted by an unlocked device of the vault; none while unlocked. */
    @Volatile private var news = 0

    private fun refreshUnsynced() {
        try {
            io.execute {
                val n = try { vaults.unsyncedCount() } catch (e: Exception) { 0 }
                val one = readMainOne()
                // A one-device vault has no other devices to have changes from.
                val c = if (vault != null || one) 0 else try { vaults.newsShown() } catch (e: Exception) { 0 }
                // The other vault's Inbox number, on its logo.
                val other = if (!twoHomes) 0 else try { homes.other?.vaults?.let { it.unsyncedCount() + it.newsShown().coerceAtLeast(0) } ?: 0 } catch (e: Exception) { 0 }
                if (n != unsynced || c != news || one != mainOne || other != otherInbox) onMain { unsynced = n; news = c; mainOne = one; otherInbox = other; publish() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /**
     * The Inbox tray (docs/APP-UI.md "Inbox"): one user check ("Open your
     * Inbox", as Get's) when there is a list to open, then what arrived and
     * what waits; none to see only who is connected. A count with no list
     * behind it (records that came before their list) is said as a count.
     */
    override fun openInbox() = onMain {
        val from = screen
        if (from !is Screen.Home && from != Screen.VaultList) return@onMain
        val locked = vault == null
        val folder = membership?.owner != null
        val empty = com.vulti.engine.UnsyncedList(emptyList(), 0)
        val listed = locked && (unsynced > 0 ||
            try { vaults.newsNotes().isNotEmpty() || vaults.newsUses().isNotEmpty() } catch (e: Exception) { false })
        if (!listed) {
            // Unlocked: what the other devices used is read from the open vault.
            val used = try { vault?.usedElsewhere().orEmpty() } catch (e: Exception) { emptyList() }
            push(Screen.Inbox(com.vulti.engine.NewsList(emptyList(), used, if (locked) news.coerceAtLeast(0) else 0), empty, locked, folder))
            return@onMain
        }
        val id = begin()
        approve(tr("Open your Inbox"), id) {
            val got = try { quick.inbox() } catch (e: Exception) { warn("inbox", e); null }
            onMain { if (id == flow && got != null && screen === from) push(Screen.Inbox(got.first, got.second, locked, folder)) }
        }
    }

    /** Shows [s] if flow [id] is still the current one. */
    private fun show(s: Screen, id: Int) = onMain { if (id == flow) show(s) }

    private fun push(s: Screen) { stack.addLast(screen); show(s) }

    private fun resting(): Screen = if (vault != null) Screen.VaultList else Screen.Home()

    private fun home() { stack.clear(); show(resting()) }

    private fun stopFlow() {
        flow++
        join = null
        cancelRun?.invoke()
        cancelRun = null
    }

    /** Who has joined, for flow [id]'s screens. */
    private fun showJoin(progress: com.vulti.engine.JoinProgress, id: Int) = onMain { if (id == flow) { join = progress; publish() } }

    /** Starts a new flow; returns its id. */
    private fun begin(): Int { stopFlow(); return flow }

    private fun formError(line: String) = onMain { formError = line; publish() }

    /**
     * The user check for [reason]; on yes the device key's window opens and
     * the quick tier counts it as an approval, then [then] runs on the auth
     * thread, inside the window (derive slots there, or do the one lookup).
     * On no: back to the resting screen if the flow is still current.
     */
    /**
     * [at] is still this computer's home and still the one that acts (read
     * as it is now, not as this thread's task was pinned): what a user
     * check was asked for is done only then.
     */
    private fun stillActing(at: com.vulti.engine.Home): Boolean = homes.home(at.number) === at && (addingHome ?: homes.front) === at

    /** [body] on the model thread, waited for. [or] when it throws or the model is closing: the waiting thread never parks for good. */
    private fun <T> onMainGet(or: T, body: () -> T): T {
        val f = CompletableFuture<T>()
        onMain { var out = or; try { out = body() } finally { f.complete(out) } }
        while (true) try { return f.get(1, java.util.concurrent.TimeUnit.SECONDS) }
            catch (_: java.util.concurrent.TimeoutException) { if (closed) return or }
            catch (_: Exception) { return or }
    }

    private fun approve(reason: String, id: Int?, onNo: () -> Unit = {}, then: () -> Unit) {
        // What is approved is the vault's that is in front now, when it is asked: that home, captured once.
        // From here until [then] has run no other vault comes to the front ([atRest]); and should the
        // home have changed all the same, or the flow ended during the check, nothing is done.
        val at = acting
        checks.incrementAndGet()
        val run = Runnable {
            try {
                if (id != null && id != flow) { onNo(); return@Runnable }
                val problem = keyProblem
                if (problem != null) { onNo(); onMain { if (id == null || id == flow) { stack.clear(); show(Screen.Result(false, problem)) } }; return@Runnable }
                val ok = verify(reason)
                if (!ok) { onNo(); onMain { if (id == null || id == flow) home() }; return@Runnable }
                if ((id != null && id != flow) || !stillActing(at)) { onNo(); return@Runnable }
                try {
                    openKeyWindow()
                    then()
                } catch (e: Exception) {
                    warn("approved", e)
                    onMain { if (id == null || id == flow) { stack.clear(); show(Screen.Result(false, tr("Not approved"))) } }
                }
            } finally { checks.decrementAndGet() }
        }
        try { auth.execute(run) } catch (e: java.util.concurrent.RejectedExecutionException) { checks.decrementAndGet() }
    }

    /** User checks asked for or up now (the app's own and the browser's), and what follows each until it is done. */
    private val checks = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Nothing is in progress that belongs to the vault in front: no user
     * check, no (+) run, no colour picker, no Get looking up, and the screen
     * is one a flow starts from (the locked home, or the open vault's list).
     * Only then may another vault come to the front (a click on its logo, the
     * browser's `front`, a `scan_ask` for the other vault). On the main thread.
     */
    private fun atRest(): Boolean = checks.get() == 0 && addingHome == null && !pickingColour && !getting &&
        (screen is Screen.Home || (vault != null && screen == Screen.VaultList))

    /**
     * The system's user check for [reason], blocking. The window shows
     * [reason] meanwhile (UiState.asking): polkit's dialog cannot. Each yes
     * is followed by exactly one DeviceKey.authorize, by the caller, at once.
     */
    private fun verify(reason: String): Boolean {
        val blocked = try { platform.userCheck.unavailableReason() } catch (e: Exception) { tr("This computer cannot confirm it is you") }
        if (blocked != null) {
            onMain { userCheckProblem = blocked; error = blocked; publish() }
            return false
        }
        onMain { asking = reason; userCheckProblem = null; publish() }
        checks.incrementAndGet()
        return try {
            platform.userCheck.verify(reason)
        } catch (e: Exception) {
            warn("user check", e)
            false
        } finally {
            checks.decrementAndGet()
            onMain { asking = null; publish() }
        }
    }

    /** Right after a yes from [verify]: the device key's window opens, and the quick tier counts the approval. */
    private fun openKeyWindow() {
        platform.deviceKey.authorize(config.keyWindowMs)
        quick.approved()
    }

    private fun newEngine(id: Int, listener: EngineListener = engineListener(id)) =
        Engine(platform.identityKey, vaults, config.finder, config.advertiser(), platform.deviceName, listener, config.engine,
            quick = quick, deviceKey = { platform.deviceKey.publicKey }).also { e -> engine = e; cancelRun = e::cancel }

    private fun newGuestHost() = GuestHost(platform.identityKey, config.advertiser(), platform.deviceName,
        config.engine.bindAddress, config.engine.helloTimeoutMs, if (config.engine.tailcat) vaults.tailcat() else null)
        .also { h -> cancelRun = h::cancel }

    // ------------------------------------------------------------ navigation

    override fun back() = onMain {
        when (val s = screen) {
            Screen.VaultList, Screen.Loading -> {}
            is Screen.Home -> if (s.found != null || s.notFound != null || s.note != null) show(Screen.Home())
            // Scan on the key check: back to the check.
            is Screen.Scan -> if (s.forKey) { if (inKeyScreens) show(Screen.CheckKey(picture = checkingPicture)) else done() } else done()
            is Screen.Busy, is Screen.ShowCode, is Screen.ShareAsk -> done()
            Screen.VaultName, Screen.NoVault, is Screen.Result -> done()
            // From the check, back to the key. A two-device vault's key screens have no
            // Not now: they stay until the key is checked (or saved on the other device).
            is Screen.CheckKey -> when (oneStep) {
                // Restore on a new device: Cancel.
                OneStep.RESTORE_QR, OneStep.RESTORE_PICTURE -> done()
                // One device: back to the picture key shown.
                OneStep.CHECK_QR, OneStep.CHECK_PICTURE -> keyShown?.let { oneStep = OneStep.PICTURE; checkQr = null; show(it) }
                else -> (keyShown ?: madeElsewhere)?.let { if (inKeyScreens) { checkQr = null; show(it) } }
            }
            // "Picture key made on <device>": its Done or Check key is the way on.
            is Screen.PictureMade -> if (!inKeyScreens) done()
            // One device: Cancel on Your QR code leaves nothing.
            Screen.KeyForm -> if (!inKeyScreens || oneStep == OneStep.QR) done()
            is Screen.KeyShown -> if (!inKeyScreens) done()
            // Back to the picture shown before, or to the key form; Cancel without the check.
            is Screen.ChoosePicture -> {
                val shown = keyShown
                when {
                    s.hiding -> {}
                    shown?.picture != null && hiddenKey != null -> show(shown)
                    emergencyShare != null -> show(Screen.KeyForm)
                    !inKeyScreens || pictureExportGuest -> done()
                }
            }
            // Cancel on "Emergency key": back to the locked home.
            is Screen.OpenKey -> done()
            Screen.KeyOpen, is Screen.RestoreOffer, Screen.SecondDevice -> done()
            Screen.KeepBackup -> backupStepDone()
            else -> {
                val prev = stack.removeLastOrNull()
                if (prev == null || (prev is Screen.Detail && vault?.entry(prev.id) == null)) home()
                else show(if (prev is Screen.Detail) prev.copy(note = null) else prev)
            }
        }
    }

    override fun done() = onMain {
        stopFlow()
        home()
    }

    override fun touch() { lastActivity = config.clock() }

    // ------------------------------------------------- unlock: this computer hosts

    override fun startUnlock() = onMain {
        if (vault != null) return@onMain
        begin()
        stack.clear()
        // A one-device main vault opens with its picture key; the code is the backup, read by Scan (SPEC.md 6.27).
        mainOne = readMainOne()
        show(if (hasMain && mainOne) Screen.KeyOpen else Screen.VaultName)
    }

    /** The main vault is on this computer alone: its roster, kept beside it, has one device. */
    private fun readMainOne(): Boolean = try { vaults.mainRoster()?.roster?.size == 1 } catch (e: Exception) { false }

    /** Choose your key on [Screen.KeyOpen]: the picture key (then its vault name), or the QR code's image (then its passphrase). */
    override fun chooseKey(file: Path) = onMain {
        if (vault != null || screen != Screen.KeyOpen) return@onMain
        io.execute {
            val read = try { EmergencyImages.read(file) } catch (e: Exception) { null }
            onMain {
                if (screen != Screen.KeyOpen) { (read as? KeyRead.Picture)?.key?.destroy(); return@onMain }
                when (read) {
                    is KeyRead.Picture -> showOpenKey(null, read.key)
                    is KeyRead.Qr -> showOpenKey(read.text.trim(), null)
                    null -> formError(tr("This picture doesn't open a vault"))
                }
            }
        }
    }

    /**
     * The typed name, the user check, then the unlock code, whatever was
     * typed: the vault's name shows the vault's code, any other name the
     * decoy vault's. Only a computer with no vault at all says so (NoVault).
     */
    override fun unlock(typed: String) = onMain {
        if (vault != null) return@onMain
        val name = try { normalizeVaultName(typed) } catch (e: Exception) { formError(tr("Not a vault name")); return@onMain }
        val id = begin()
        show(Screen.Busy())
        approve(tr("Unlock vault"), id) {
            val at = vaults.locate(name)
            if (!at.hasVault) {
                at.close()
                onMain { if (id == flow) { noVaultName = name; show(Screen.NoVault) } }
                return@approve
            }
            runEngine(id, at) { e -> e.host(at) }
        }
    }

    override fun matchesTypedName(again: String): Boolean {
        val n = noVaultName ?: return false
        return try { normalizeVaultName(again) == n } catch (e: Exception) { false }
    }

    // ------------------------------------------------------------ setup: host

    /**
     * Create vault: a new user check finds the (empty) slots again, then the
     * other devices scan: one with [twoDevices] (this computer, one other
     * device and an emergency key; then the key screens), two otherwise.
     */
    override fun createVault(again: String, twoDevices: Boolean, oneDevice: Boolean) = onMain {
        val name = noVaultName ?: return@onMain
        if (!matchesTypedName(again)) { formError(tr("Names don't match")); return@onMain }
        val id = begin()
        show(Screen.Busy())
        approve(tr("Add vault"), id) {
            val at = vaults.locate(name)
            if (!at.isEmpty) { at.close(); show(Screen.Result(false, tr("Already set up")), id); return@approve }
            if (oneDevice) { prepareAlone(id, at); return@approve }
            worker.execute {
                if (id != flow) { at.close(); return@execute }
                val host = newGuestHost()
                val listener = object : SetupListener {
                    override fun onSetupQr(phone: Int, qr: String) = show(Screen.ShowCode(when {
                        twoDevices -> tr("Scan with your other device")
                        phone == 1 -> tr("Scan with your second device")
                        else -> tr("Scan with your third device")
                    }, qr), id)
                    override fun onCreating() = show(Screen.Busy(tr("Creating vault")), id)
                    override fun onJoin(progress: com.vulti.engine.JoinProgress) = showJoin(progress, id)
                }
                qrRunning(true)
                val created = try {
                    SetupHost(platform.identityKey, vaults, host, listener, platform.deviceName).run(at, twoDevices)
                } catch (e: Throwable) {
                    warn("setup", e)
                    cancelRun = null
                    qrRunning(false)
                    onMain {
                        hasMain = anyVault(hasMain)
                        if (id == flow) {
                            if (e is CancelledException) home() else { stack.clear(); show(Screen.Result(false, failureLine(reasonOf(e)))) }
                        }
                    }
                    return@execute
                }
                cancelRun = null
                qrRunning(false)
                // Saved: the vault exists now, and this computer opens it at once (it holds the entry key anyway).
                // With two devices, then the key screens, while unlocked.
                onMain {
                    hasMain = true
                    enterUnlocked(created.session, null, id)
                    val key = created.emergency
                    val picture = created.picture
                    if (key == null) { created.link?.close(); return@onMain }
                    if (vault !== created.session) { key.destroy(); picture?.destroy(); created.link?.close(); return@onMain }
                    emergencyShare = key
                    hiddenKey = picture
                    created.link?.let { startKeyLink(it, setup = true, hostName = null) }
                    show(Screen.KeyForm)
                }
            }
        }
    }

    // --------------------------------------------- setup on one device (SPEC.md 6.27)

    /**
     * One device: this computer runs the sessions of 1, 4 and 5 itself, with
     * no QR and no network, and makes the vault in memory; then the key
     * screens. Nothing is saved until the code and the key are checked.
     */
    private fun prepareAlone(id: Int, at: Located) {
        show(Screen.Busy(tr("Creating vault")), id)
        worker.execute {
            val made = if (id != flow) null else try {
                com.vulti.engine.OneDevice.prepare(at, uniffi.vulti_ffi.ownIdentity(platform.identityKey))
            } catch (e: Throwable) { warn("one device", e); null }
            if (made == null) at.close()
            onMain {
                if (made == null) { if (id == flow) { stack.clear(); show(Screen.Result(false, tr("Could not create the vault"))) }; return@onMain }
                if (id != flow) { made.discard(); return@onMain }
                startOneKeys(alone = made)
            }
        }
    }

    /** The one-device key screens begin, at "Your QR code": a setup or restore's [alone], or Make a new code and key's [keys]. */
    private fun startOneKeys(alone: com.vulti.engine.AloneSetup? = null, keys: com.vulti.engine.NewKeys? = null) {
        dropKey()
        this.alone = alone
        this.newKeys = keys
        oneStep = OneStep.QR
        stack.clear()
        show(Screen.KeyForm)
    }

    /** Make key on a one-device vault's "Your QR code": the QR code under [passphrase] (share 4, and share 5 sealed under the picture key). */
    private fun makeOneQr(passphrase: String, again: String) {
        val a = alone
        val nk = newKeys
        if (screen != Screen.KeyForm || (a == null && nk == null)) return
        val name = a?.vaultName ?: nk!!.vaultName
        val min = uniffi.vulti_ffi.minPassphraseLength().toInt()
        when {
            passphrase.length < min -> { formError(trn(min, "At least {0} characters")); return }
            passphrase != again -> { formError(tr("Not the same passphrase")); return }
            isVaultName(passphrase, name) -> { formError(tr("Use something other than the vault's name")); return }
        }
        io.execute {
            val qr = try { a?.qr(passphrase, name) ?: nk!!.qr(passphrase, name) } catch (e: Exception) { warn("one device qr", e); null }
            onMain {
                if (alone !== a || newKeys !== nk || screen != Screen.KeyForm) return@onMain
                if (qr == null) { formError(tr("Could not make the key")); return@onMain }
                val shown = Screen.KeyShown(qr, null, 0)
                keyShown = shown
                show(shown)
            }
        }
    }

    /** Next: from the QR code to the picture key's picture; from the picture key to the QR code's check. */
    override fun nextKey() = onMain {
        val s = screen as? Screen.KeyShown ?: return@onMain
        val picture = alone?.picture ?: newKeys?.picture ?: return@onMain
        when (oneStep) {
            OneStep.QR -> if (s.qr != null) {
                oneStep = OneStep.PICTURE
                hiddenKey = picture
                show(Screen.ChoosePicture(check = true))
            }
            OneStep.PICTURE -> if (s.picture != null) {
                oneStep = OneStep.CHECK_QR
                checkQr = null
                show(Screen.CheckKey(picture = false))
            }
            else -> {}
        }
    }

    /**
     * The check of a one-device setup (or restore): the key read back must be
     * the one asked for, the QR code then the picture key. After both, the
     * vault is saved and opens here with the QR code's share held (Add device
     * and new keys need a key); then Back up your vault, or the restore's files.
     */
    private fun checkOne(a: com.vulti.engine.AloneSetup, key: uniffi.vulti_ffi.EmergencyKey) {
        val step = oneStep
        io.execute {
            val id = try { a.keyId(key) } catch (e: Exception) { null } finally { key.destroy() }
            val picture = id == com.vulti.engine.SPARE_ID
            val line = oneCheckLine(id != null, picture, step)
            if (line != null || !picture) {
                onMain {
                    if (alone !== a || screen !is Screen.CheckKey) return@onMain
                    if (line != null) { formError(line); return@onMain }
                    oneStep = OneStep.CHECK_PICTURE
                    checkQr = null
                    show(Screen.CheckKey(picture = true))
                }
                return@execute
            }
            val session = try { com.vulti.engine.OneDevice.commit(vaults, a) } catch (e: Exception) { warn("one device commit", e); null }
            onMain {
                if (alone !== a) { session?.lock(); a.qrKey.destroy(); return@onMain }
                // Saved: the key screens end without discarding it; the QR code's share is the open vault's key.
                alone = null
                oneStep = null
                if (session == null) { a.qrKey.destroy(); stack.clear(); show(Screen.Result(false, tr("Could not save the vault"))); return@onMain }
                hasMain = true
                mainOne = true
                enterUnlocked(session, null, flow)
                if (vault !== session) { a.qrKey.destroy(); return@onMain }
                emergency = a.qrKey
                val restored = restoreFile
                restoreFile = null
                if (restored != null) { if (restored.second > 0) restoreFiles(session, restored.first) }
                else show(Screen.KeepBackup)
                publish()
            }
        }
    }

    /** What a one-device check says: [ok] the key is one of the keys checked; [picture] it is the picture key. Null: it passes. */
    private fun oneCheckLine(ok: Boolean, picture: Boolean, step: OneStep?): String? = when {
        !ok -> tr("That isn't this vault's key")
        picture && step == OneStep.CHECK_QR -> tr("That's your picture key. Check your QR code here.")
        !picture && step == OneStep.CHECK_PICTURE -> tr("That's your QR code. Check your picture key here.")
        else -> null
    }

    /** Make a new code and key: the same checks; after both, the new share is saved and the old code and key stop working. */
    private fun checkNewKeys(nk: com.vulti.engine.NewKeys, key: uniffi.vulti_ffi.EmergencyKey) {
        val step = oneStep
        val picture = key.isHidden()
        io.execute {
            val ok = try { nk.check(key); true } catch (e: Exception) { false } finally { key.destroy() }
            val line = oneCheckLine(ok, picture, step)
            if (line != null || !picture) {
                onMain {
                    if (newKeys !== nk || screen !is Screen.CheckKey) return@onMain
                    if (line != null) { formError(line); return@onMain }
                    oneStep = OneStep.CHECK_PICTURE
                    checkQr = null
                    show(Screen.CheckKey(picture = true))
                }
                return@execute
            }
            var reopened: Outcome.Recovered? = null
            val saved = try { reopened = com.vulti.engine.OneDevice.commitNewKeys(vaults, nk); true } catch (e: Exception) { warn("new keys", e); false }
            onMain {
                if (newKeys !== nk) { reopened?.let { it.vault.lock(); it.emergency.destroy() }; return@onMain }
                newKeys = null
                oneStep = null
                stack.clear()
                // Opened again with the new code's share (APP-PROTOCOL.md "Ending unlocked"): back to the list.
                reopened?.let { r ->
                    // Held before the list first shows, so no state says unlocked without it.
                    emergency = r.emergency
                    enterUnlocked(r.vault, null, flow)
                    if (vault !== r.vault) { emergency = null; r.emergency.destroy() }
                    publish()
                    return@onMain
                }
                show(if (saved) Screen.Result(true, tr("New code and key checked"), tr("Your old code and key no longer open the vault"))
                     else Screen.Result(false, tr("Could not save the new keys")))
            }
        }
    }

    /** Not now on Back up your vault, or a backup saved there: Add a second device. */
    override fun backupStepDone() = onMain { if (screen == Screen.KeepBackup && vault != null) show(Screen.SecondDevice) }

    override fun backupNotNow() = onMain { backupLater = true; publish() }

    // ------------------------------------------------------- automatic backup
    // One-device vaults: the encrypted backup, with its files, written to a
    // folder the user chose after every change, replacing the last one.

    override fun autoBackupTo(folder: Path) = onMain {
        val v = vault ?: return@onMain
        if (!openOne) return@onMain
        // A new name with every folder: never the vault's name.
        val to = com.vulti.engine.AutoBackup(folder.toAbsolutePath().toString(), com.vulti.engine.AutoBackup.newFileName())
        io.execute {
            val kept = try { v.slot.setAutoBackup(to); true } catch (e: Exception) { warn("backup folder", e); false }
            onMain {
                if (vault !== v) return@onMain
                if (!kept) { error = tr("Could not turn on automatic backup"); publish(); return@onMain }
                autoBackupFailed = false
                exportNote = null
                publish()
                writeAutoBackup(first = true)
            }
        }
    }

    override fun stopAutoBackup() = onMain {
        val v = vault ?: return@onMain
        autoBackupTimer?.cancel(false); autoBackupTimer = null
        autoBackupAgain = false
        autoBackupFailed = false
        io.execute {
            try { v.slot.setAutoBackup(null) } catch (e: Exception) { warn("backup folder", e) }
            onMain { publish() }
        }
    }

    /**
     * After every change, and after unlock: when automatic backup is on and the vault is not
     * what the last backup held, one is written a little later (a run of changes makes one).
     */
    private fun autoBackupCheck(v: VaultSession) {
        if (vault !== v || !openOne) return
        val due = try {
            val s = v.slot.state
            s?.autoBackup != null && !com.vulti.engine.BackupMark.holds(s.backup, v.contents.entries)
        } catch (e: Exception) { false }
        if (!due) return
        autoBackupTimer?.cancel(false)
        autoBackupTimer = try { timers.schedule({ onMain { writeAutoBackup() } }, config.autoBackupMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
    }

    /** Writes the automatic backup now, off this thread. [first]: the one made when the folder was chosen. */
    private fun writeAutoBackup(first: Boolean = false) {
        val v = vault ?: return
        val to = try { v.slot.state?.autoBackup } catch (e: Exception) { null } ?: return
        autoBackupTimer?.cancel(false); autoBackupTimer = null
        if (autoBackupWriting) { autoBackupAgain = true; return }
        autoBackupWriting = true
        backupIo.execute {
            // What this backup holds at least: a change made while it is written asks for another.
            val entries = v.contents.entries
            val ok = try { writeAutoBackupFile(v, to); true } catch (e: Exception) { warn("automatic backup", e); false }
            // The mark, as a backup saved by hand leaves it: "Last backup" shows this one.
            if (ok) try { v.slot.setBackedUp(entries, System.currentTimeMillis() / 1000) } catch (e: Exception) { warn("backup mark", e) }
            onMain {
                autoBackupWriting = false
                val again = autoBackupAgain
                autoBackupAgain = false
                if (vault !== v) return@onMain
                // Stopped or another folder since: this write says nothing about the setting now.
                if (try { v.slot.state?.autoBackup } catch (e: Exception) { null } == to) {
                    autoBackupFailed = !ok
                    // One-device setup's Back up your vault: written, so on to Add a second device.
                    if (first && screen == Screen.KeepBackup) { if (ok) { show(Screen.SecondDevice) } else { error = AUTO_BACKUP_FAILED; publish() } }
                    else publish()
                }
                if (again) writeAutoBackup()
            }
        }
    }

    /** The backup as [to]'s file: written whole beside it, then moved into its place, so the file is never a cut-short backup. */
    private fun writeAutoBackupFile(v: VaultSession, to: com.vulti.engine.AutoBackup) {
        val target = Path.of(to.folder).resolve(to.file)
        val tmp = target.resolveSibling(to.file + ".tmp")
        try {
            Files.newOutputStream(tmp).buffered().use { out -> v.writeBackup(out, true); out.flush() }
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            try { Files.deleteIfExists(tmp) } catch (_: Exception) {}
        }
    }

    /**
     * Backup and export, Make a new code and key (one-device vault): this
     * computer and the key the vault was opened with make a new code and key,
     * here. The vault locks first (its open copy would save the old share over
     * the new one) and is found again under its name, under the approval.
     */
    override fun makeNewKeys() = onMain {
        val session = vault ?: return@onMain
        val held = emergency ?: return@onMain
        if (!openOne) return@onMain
        val name = session.slot.name
        val id = begin()
        show(Screen.Busy())
        approve(tr("Make a new code and key"), id) {
            val copy = CompletableFuture<uniffi.vulti_ffi.KeyShare?>()
            copy.complete(onMainGet<uniffi.vulti_ffi.KeyShare?>(null) {
                // A copy: the lock destroys the share the vault was opened with.
                val k = if (vault === session) try { uniffi.vulti_ffi.KeyShare.fromBytes(held.toBytes()) } catch (e: Exception) { null } else null
                if (vault === session) closeVault(revoke = false)
                publish()
                k
            })
            val key = copy.get() ?: run { show(Screen.Result(false, tr("Could not make new keys")), id); return@approve }
            show(Screen.Busy(tr("Making new keys")), id)
            val at = vaults.locate(name)
            val made = try {
                if (!at.hasVault) null else com.vulti.engine.OneDevice.newKeys(at, key)
            } catch (e: Throwable) { warn("new keys", e); null } finally { key.destroy() }
            if (made == null) { at.close(); show(Screen.Result(false, tr("Could not make new keys")), id); return@approve }
            onMain { if (id != flow) made.discard() else startOneKeys(keys = made) }
        }
    }

    // ------------------------------------------------ restore on a new device (SPEC.md 6.27)

    /** Opening with [key] found no vault for [name] here: the key is kept for the restore, and "No vault here". */
    private fun offerRestore(name: String, key: uniffi.vulti_ffi.EmergencyKey) {
        dropKey()
        restoreRead = RestoreRead(name, key, key.isHidden())
        stack.clear()
        show(Screen.RestoreOffer())
    }

    /** Choose backup: its head is read and kept; then the other key, on the check screen. */
    override fun restoreChooseBackup(file: Path) = onMain {
        val r = restoreRead ?: return@onMain
        if (screen !is Screen.RestoreOffer) return@onMain
        io.execute {
            val result: Any = try {
                Files.newInputStream(file).buffered().use { com.vulti.engine.RestoreOnNewDevice.head(it) }
            } catch (e: Exception) { e }
            onMain {
                if (restoreRead !== r || screen !is Screen.RestoreOffer) return@onMain
                if (result !is ByteArray) { show(Screen.RestoreOffer(com.vulti.engine.RestoreOnNewDevice.describe(result as Throwable))); return@onMain }
                r.file = file
                r.head = result
                oneStep = if (r.firstPicture) OneStep.RESTORE_QR else OneStep.RESTORE_PICTURE
                checkQr = null
                show(Screen.CheckKey(picture = !r.firstPicture))
            }
        }
    }

    /**
     * The other key read: "Restore <vault>?", then the vault opens from the
     * backup and both keys and is reshared to a new code and key, all in
     * memory; then the one-device setup's key screens. A refusal stays on the
     * other key, saying why.
     */
    private fun restoreWith(r: RestoreRead, key: uniffi.vulti_ffi.EmergencyKey) {
        val picture = key.isHidden()
        if (picture == r.firstPicture) {
            key.destroy()
            formError(if (picture) tr("That's the same key. Use your QR code") else tr("That's the same code. Use your picture key"))
            return
        }
        val head = r.head ?: run { key.destroy(); return }
        val back = Screen.CheckKey(picture = !r.firstPicture)
        approve(tr("Restore {0}?", r.name), null, onNo = { key.destroy() }) {
            onMain { if (restoreRead === r) show(Screen.Busy(tr("Restoring"))) }
            val at = vaults.locate(r.name)
            val prepared = try {
                com.vulti.engine.RestoreOnNewDevice.prepare(head, r.first, key, at, uniffi.vulti_ffi.ownIdentity(platform.identityKey))
            } catch (e: Exception) {
                at.close()
                warn("restore on a new device", e)
                val line = if (e is com.vulti.engine.ProtocolException && e.message == "already set up") tr("A vault with this name is already on this device")
                    else com.vulti.engine.RestoreOnNewDevice.describe(e)
                onMain { if (restoreRead === r) { show(back); formError = line; publish() } }
                null
            } finally { key.destroy() }
            if (prepared != null) onMain {
                if (restoreRead !== r) { prepared.setup.discard(); return@onMain }
                val file = r.file
                restoreRead = null
                r.first.destroy()
                startOneKeys(alone = prepared.setup)
                restoreFile = file?.let { it to prepared.files }
            }
        }
    }

    /** Restore on a new device, once the vault is open: the backup's files, then the list. */
    private fun restoreFiles(session: VaultSession, file: Path) {
        exportBusy = true
        publish()
        io.execute {
            val failed = try { Files.newInputStream(file).buffered().use { session.restoreBackup(it) }; null } catch (e: Exception) {
                warn("restore files", e); com.vulti.engine.BackupText.describe(e)
            }
            onMain { if (vault === session) { exportBusy = false; if (failed != null) error = failed; publish() } }
        }
    }

    // ---------------------------------------- setup with two devices: the key

    /**
     * The key screens must end with the check: a two-device setup (the key's
     * share) or a two-device vault's export hosted here (its [keyCheck]).
     */
    private val inKeyScreens: Boolean get() = emergencyShare != null || keyCheck != null || alone != null || newKeys != null ||
        restoreRead?.head != null

    /** The key screens: leaving them for any other screen ends them ([dropKey]). */
    private fun isKeyScreen(s: Screen) = s is Screen.KeyForm || s is Screen.KeyShown || s is Screen.ChoosePicture || s is Screen.CheckKey ||
        s is Screen.PictureMade || (s is Screen.Scan && s.forKey) ||
        // Restore on a new device: "No vault here", and its "Restoring".
        s is Screen.RestoreOffer || (s is Screen.Busy && restoreRead != null)

    /** The check reads back a picture first: the key shown is one, or the picture was made on another device. */
    private val checkingPicture: Boolean get() = oneStep?.let { it == OneStep.CHECK_PICTURE || it == OneStep.RESTORE_PICTURE }
        ?: keyShown?.let { it.picture != null } ?: (madeElsewhere != null)

    /**
     * The key screens' secrets go: the key's share, the picture key, the key
     * shown, a QR read for the check; and the connections still open for
     * them close (APP-PROTOCOL.md "The picture on every device", live only).
     */
    private fun dropKey() {
        emergencyShare?.let { k -> emergencyShare = null; try { k.destroy() } catch (_: Exception) {} }
        keyCheck?.let { c -> keyCheck = null; try { c.close() } catch (_: Exception) {} }
        // The link first: it may be checking a picture with the picture key.
        pictureLink?.let { l -> pictureLink = null; try { l.close() } catch (_: Exception) {} }
        dropPictureKey()
        pictureMadeHere = false
        pictureSetup = false
        pictureHostName = null
        pictureExportGuest = false
        madeWhileHiding = null
        madeElsewhere = null
        keyShown = null
        checkQr = null
        // A one-device vault whose keys were not both checked was never saved: nothing is left.
        alone?.let { a -> alone = null; try { a.discard() } catch (_: Exception) {} }
        // Make a new code and key not finished: the old code and key still open the vault.
        newKeys?.let { k -> newKeys = null; try { k.discard() } catch (_: Exception) {} }
        // Restore on a new device left before its new code and key were checked: nothing was saved.
        restoreRead?.let { r -> restoreRead = null; try { r.first.destroy() } catch (_: Exception) {} }
        restoreFile = null
        oneStep = null
        keyUnconfirmed = null
    }

    /**
     * The picture key alone goes (made elsewhere, or the connection closed):
     * never written anywhere. While [pictureLink] is open it only moves to
     * [spentKey], to check the pictures that come over it.
     */
    private fun dropPictureKey() {
        hiddenKey?.let { k ->
            hiddenKey = null
            if (pictureLink != null && spentKey == null) spentKey = k else try { k.destroy() } catch (_: Exception) {}
        }
        if (pictureLink == null) spentKey?.let { k -> spentKey = null; try { k.destroy() } catch (_: Exception) {} }
    }

    /**
     * The connections a `done` with `picture_key` left open, for these key
     * screens: [setup] (else an export, hosted by [hostName] when this
     * computer is its guest). The other devices' messages come to the model.
     */
    private fun startKeyLink(link: KeyLink, setup: Boolean, hostName: String?, exportGuest: Boolean = false) {
        pictureLink?.let { try { it.close() } catch (_: Exception) {} }
        pictureLink = link
        pictureMadeSent = java.util.concurrent.atomic.AtomicBoolean(false)
        pictureMadeHere = false
        pictureSetup = setup
        pictureHostName = hostName
        pictureExportGuest = exportGuest
        link.start(object : KeyLink.Listener {
            override fun onPictureMade(by: String) = onMain { pictureMadeOn(link, by) }
            override fun onKeyChecked(by: String) = onMain { keyCheckedOn(link, by) }
            override fun onClosed() = onMain { pictureLinkClosed(link) }
            override fun onPicture(by: String, n: Int, png: ByteArray, pixels: EmergencyImages.Pixels) =
                onMain { pictureArrived(link, by, png, pixels) }
            override fun onEverywhere(n: Int) = onMain { publish() }
        })
    }

    /**
     * The picture [by] made, whole and checked against this device's picture
     * key (APP-PROTOCOL.md "The picture on every device"): shown as this
     * device's key screen, "Made on <by>", with no Choose another picture,
     * in place of "Picture key made on <by>" or of an earlier one from it.
     * Under the check, it becomes the screen Back returns to. Live only: in
     * memory, gone with the key screens.
     */
    private fun pictureArrived(link: KeyLink, by: String, png: ByteArray, px: EmergencyImages.Pixels) {
        if (pictureLink !== link || pictureMadeHere) return
        val shown = Screen.KeyShown(null, px.rgba, px.width, px.height, check = inKeyScreens && !pictureExportGuest,
            another = false, png = png, madeOn = by)
        fun here(k: Screen?) = (k is Screen.PictureMade && k.by == by) || (k is Screen.KeyShown && k.madeOn == by)
        val s = screen
        when {
            here(s) -> { keyShown = shown; stack.clear(); show(shown) }
            (s is Screen.CheckKey || (s is Screen.Scan && s.forKey)) && here(keyShown ?: madeElsewhere) -> keyShown = shown
        }
    }

    /**
     * `picture_made` from device [by]: if no picture was made here and none
     * is being hidden, the picture key goes and the picture choice (in
     * setup, the form choice) gives way to "Picture key made on <by>". One
     * made here, or being hidden, is kept: two pictures of one key both open
     * the vault.
     */
    private fun pictureMadeOn(link: KeyLink, by: String) {
        if (pictureLink !== link || pictureMadeHere) return
        val s = screen
        if (s is Screen.ChoosePicture && s.hiding) { if (madeWhileHiding == null) madeWhileHiding = by; return }
        dropPictureKey()
        if (s is Screen.ChoosePicture || s == Screen.KeyForm) {
            // Its picture comes next over the open connection.
            val made = Screen.PictureMade(by, check = inKeyScreens && !pictureExportGuest, receiving = true)
            madeElsewhere = made
            stack.clear()
            show(made)
        }
    }

    /**
     * `key_checked` from device [by]: a device that keeps the "key not
     * checked" flag clears it, as a pass here would; if the key screens are
     * still up, the check's tick, "Checked on <by>".
     */
    private fun keyCheckedOn(link: KeyLink, by: String) {
        if (pictureLink !== link) return
        val v = vault
        val c = keyCheck
        val flagged = inKeyScreens
        io.execute {
            try { if (c != null) c.savedElsewhere() else if (flagged && v != null) KeyFlag.clear(v.slot) } catch (e: Exception) { warn("key checked elsewhere", e) }
            onMain {
                if (pictureLink !== link || !isKeyScreen(screen)) return@onMain
                stack.clear()
                show(Screen.Result(true, tr("Emergency key checked"), checkedOn(by)))
            }
        }
    }

    /**
     * A guest's connection to the host closed: the picture key goes. On the
     * picture choice with no picture made here: "No picture was made here",
     * where to make it now, and Done. A picture made here stays shown, with
     * no Choose another picture.
     */
    private fun pictureLinkClosed(link: KeyLink) {
        if (pictureLink !== link) return
        pictureLink = null
        try { link.close() } catch (_: Exception) {}
        dropPictureKey()
        keyShown = keyShown?.takeIf { it.picture != null }?.withoutAnother() ?: keyShown
        when (val s = screen) {
            is Screen.ChoosePicture -> if (!pictureMadeHere) {
                stack.clear()
                show(Screen.Result(false, NO_PICTURE_MADE, makeItOn(if (pictureSetup) null else pictureHostName)))
            } else keyShown?.let { show(it) }
            is Screen.KeyShown -> if (s.picture != null) keyShown?.let { show(it) }
            // No picture came before the connection closed: the line stays, with nothing more to wait for.
            is Screen.PictureMade -> if (s.receiving) { stack.clear(); show(s.copy(receiving = false).also { madeElsewhere = it }) }
            else -> {}
        }
        madeElsewhere?.let { if (it.receiving) madeElsewhere = it.copy(receiving = false) }
    }

    /**
     * Make key on [Screen.KeyForm]: [picture] (no passphrase: the picture to
     * hide the setup's picture key in, next) or a QR under [passphrase], typed
     * twice, at least `minPassphraseLength()` and not the vault's name. Then
     * the key screen.
     */
    override fun makeEmergencyKey(picture: Boolean, passphrase: String, again: String) = onMain {
        if (screen == Screen.ExportKey) { exportKey(picture, passphrase, again); return@onMain }
        // One device: share 4 is always the QR code.
        if (alone != null || newKeys != null) { if (!picture) makeOneQr(passphrase, again); return@onMain }
        val key = emergencyShare ?: return@onMain
        if (screen !is Screen.KeyForm) return@onMain
        val name = vault?.slot?.name ?: keyCheck?.vaultName ?: return@onMain
        if (picture) {
            // The picture key setup made; an older host sends none.
            if (hiddenKey == null) {
                // The connection to the host closed (the picture key went with it); else an older host sent none.
                if (pictureSetup && pictureLink == null) { stack.clear(); show(Screen.Result(false, NO_PICTURE_MADE, makeItOn(null))) }
                else formError(tr("Could not make the key"))
                return@onMain
            }
            show(Screen.ChoosePicture(check = true, back = true))
            return@onMain
        }
        val min = uniffi.vulti_ffi.minPassphraseLength().toInt()
        when {
            passphrase.length < min -> { formError(trn(min, "At least {0} characters")); return@onMain }
            passphrase != again -> { formError(tr("Not the same passphrase")); return@onMain }
            isVaultName(passphrase, name) -> { formError(tr("Use something other than the vault's name")); return@onMain }
        }
        io.execute {
            // The other device of the setup shows the same key.
            val shown = try {
                Screen.KeyShown(uniffi.vulti_ffi.sealEmergencyKey(key, passphrase, name), null, 0)
            } catch (e: Exception) {
                warn("emergency key", e)
                null
            }
            onMain {
                if (emergencyShare !== key || screen !is Screen.KeyForm) return@onMain
                if (shown == null) { formError(tr("Use something other than the vault's name")); return@onMain }
                keyShown = shown
                show(shown)
            }
        }
    }

    private fun isVaultName(passphrase: String, name: String): Boolean =
        try { normalizeVaultName(passphrase) == name } catch (e: Exception) { false }

    /**
     * Saved on my other device, on [Screen.KeyForm]: this computer clears its
     * "key not checked" flag, as a passed check does, and the key screens end.
     */
    override fun keySavedElsewhere() = onMain {
        if (emergencyShare == null || screen !is Screen.KeyForm) return@onMain
        val v = vault
        val c = keyCheck
        // The check (the guest's slots) stays open until the key screens end, after the write.
        io.execute {
            try { if (c != null) c.savedElsewhere() else if (v != null) KeyFlag.clear(v.slot) } catch (e: Exception) { warn("key saved elsewhere", e) }
            onMain { if (vault === v && keyCheck === c && screen is Screen.KeyForm) done() }
        }
    }

    /** Choose another picture, on the key picture: the same key, in another picture. */
    override fun chooseAnotherPicture() = onMain {
        val s = screen as? Screen.KeyShown ?: return@onMain
        // A picture made elsewhere and sent here has none.
        if (s.picture == null || !s.another || s.madeOn != null || hiddenKey == null) return@onMain
        show(Screen.ChoosePicture(check = s.check, back = true))
    }

    /** Upload a picture, or one dropped on [Screen.ChoosePicture]: the key hidden in it. */
    override fun hideInPicture(file: Path) = onMain { hideIn { EmergencyImages.pixels(file) } }

    /** A gallery picture: the key hidden in it, made at [GALLERY_WIDTH] x [GALLERY_HEIGHT]. */
    override fun hideInGallery(index: Int) = onMain {
        if (index < 0 || index >= uniffi.vulti_ffi.emergencyGalleryCount().toInt()) return@onMain
        hideIn {
            EmergencyImages.Pixels(uniffi.vulti_ffi.emergencyGalleryPicture(index.toUInt(), GALLERY_WIDTH.toUInt(), GALLERY_HEIGHT.toUInt()),
                GALLERY_WIDTH, GALLERY_HEIGHT)
        }
    }

    /**
     * Hides [hiddenKey] in the picture [pixels] reads (seconds, off the main
     * thread), then shows it; a picture that can't hold the key stays on the
     * choice with [PICTURE_CANT_HOLD].
     */
    private fun hideIn(pixels: () -> EmergencyImages.Pixels?) {
        val s = screen as? Screen.ChoosePicture ?: return
        val key = hiddenKey ?: return
        if (s.hiding) return
        val busy = s.copy(hiding = true, error = null)
        show(busy)
        val link = pictureLink
        val sent = pictureMadeSent
        val by = platform.deviceName
        // An export guest that makes the picture in a two-device vault: its run ends with the check too.
        val exportCheck = pictureExportGuest && keyCheck != null
        link?.startHiding()
        pictures.execute {
            var why = PICTURE_CANT_HOLD
            val shown = try {
                val px = pixels()
                if (px == null) { why = PICTURE_NOT_AN_IMAGE; null } else {
                    val m = key.hide(px.rgba, px.width.toUInt(), px.height.toUInt())
                    // The first picture made here: the other devices are told (a failed send is ignored).
                    if (link != null && sent.compareAndSet(false, true)) try { link.pictureMade(by) } catch (_: Exception) {}
                    // Its file, as Save to Files writes it; each picture made here goes, whole, to the other
                    // devices as a JPEG, a fifth of the size (n = 1, 2, ...).
                    val img = EmergencyImages.image(m.rgba, m.width.toInt(), m.height.toInt())
                    val png = EmergencyImages.png(img)
                    if (link != null) try { link.sendPicture(by, EmergencyImages.jpeg(img)) } catch (_: Exception) {}
                    Screen.KeyShown(null, m.rgba, m.width.toInt(), m.height.toInt(), check = s.check || exportCheck, png = png)
                }
            } catch (e: VultiException.Other) {
                null
            } catch (e: Exception) {
                warn("picture key", e)
                null
            }
            onMain {
                if (shown == null) link?.hideFailed()
                if (screen !== busy || hiddenKey !== key) return@onMain
                if (shown == null) {
                    show(busy.copy(hiding = false, error = why))
                    // Made elsewhere while this one was hiding, and none made here: the picture key goes now.
                    madeWhileHiding?.let { by -> madeWhileHiding = null; if (link != null) pictureMadeOn(link, by) }
                    return@onMain
                }
                madeWhileHiding = null
                pictureMadeHere = true
                keyShown = shown
                show(shown)
            }
        }
    }

    /**
     * The key an export made. Hosted by another device: a QR it handed
     * over, here too, with Done (the host runs a two-device vault's check);
     * or the picture key it handed over, with the same picture choice and
     * [link] open to the host, ending with the check only if the picture is
     * made here in a two-device vault. Hosted here: a QR, or the picture to
     * hide the picture key in ([link] open to the guests); with [check] in a
     * two-device vault (Check key, then the check), with Done in a
     * three-device one.
     */
    private fun showHandedKey(qr: String?, picture: uniffi.vulti_ffi.HiddenPicture?, check: com.vulti.engine.KeyCheck? = null,
        link: com.vulti.engine.PictureLink? = null, unconfirmed: String? = null) {
        dropKey()
        keyUnconfirmed = unconfirmed
        if (qr != null) { keyCheck = check; val s = Screen.KeyShown(qr, null, 0, check = check != null); keyShown = s; show(s); return }
        val key = picture ?: run { check?.close(); link?.close(); return }
        // After: leaving the key screens drops them.
        hiddenKey = key
        keyCheck = check
        // A guest's picture choice (the host handed the picture key over): Cancel, and the check only once the picture is made here.
        val guest = link != null && !link.isHost
        if (link != null) startKeyLink(EngineKeyLink(link), setup = false, hostName = link.hostName.ifBlank { null }, exportGuest = guest)
        show(Screen.ChoosePicture(check = check != null && !guest))
    }

    /** Save image: the key shown, as a PNG with no metadata, to [target] (the "save as" dialog's choice). */
    override fun saveKeyImage(target: Path) = onMain {
        val s = screen as? Screen.KeyShown ?: return@onMain
        io.execute {
            val ok = try {
                // The picture's file as made (and sent), or as it came from the device that made it.
                val png = s.png ?: EmergencyImages.png(
                    if (s.picture != null) EmergencyImages.image(s.picture, s.width, s.height) else QrCodes.image(QrCodes.matrix(s.qr!!), 12))
                Fs.writeAtomic(target, png)
                true
            } catch (e: Exception) {
                warn("save key", e)
                false
            }
            if (!ok) onMain { error = tr("Not saved"); publish() }
        }
    }

    /** Check key: "Check your emergency key". */
    override fun checkEmergencyKey() = onMain {
        val s = screen
        if (!inKeyScreens || !(s is Screen.KeyShown || s is Screen.PictureMade && s.check)) return@onMain
        checkQr = null
        show(Screen.CheckKey(picture = checkingPicture))
    }

    /**
     * Choose image, or an image dropped on the check: the key picture, or an
     * image of the key's QR (whose passphrase is asked for next).
     */
    override fun keyImage(file: Path) = onMain {
        if (screen !is Screen.CheckKey) return@onMain
        io.execute {
            val read = try { EmergencyImages.read(file) } catch (e: com.vulti.engine.NoKeyInPictureException) { null } catch (e: Exception) { warn("key image", e); null }
            onMain {
                if (screen !is Screen.CheckKey || !inKeyScreens) { (read as? KeyRead.Picture)?.key?.destroy(); return@onMain }
                when (read) {
                    null -> formError(tr("This picture doesn't open a vault"))
                    is KeyRead.Qr -> { checkQr = read.text; show(Screen.CheckKey(askPassphrase = true)) }
                    is KeyRead.Picture -> checkKey(read.key)
                }
            }
        }
    }

    /** The passphrase of the QR the check read. */
    override fun keyPassphrase(passphrase: String) = onMain {
        val text = checkQr ?: return@onMain
        if (screen !is Screen.CheckKey) return@onMain
        val key = try { com.vulti.engine.Emergency.open(text, passphrase) } catch (e: Exception) { formError(tr("Wrong passphrase")); return@onMain }
        checkKey(key)
    }

    /** Scan on the check: the camera (or a picture, or the clipboard) for the printed key's QR. */
    override fun scanForCheck() = onMain {
        if (!inKeyScreens || screen !is Screen.CheckKey) return@onMain
        checkQr = null
        stopCamera()
        val opened = CompletableFuture<Boolean>()
        startCamera(opened)
        val camera = try {
            opened.get(CAMERA_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            true
        } catch (e: Exception) {
            false
        }
        show(Screen.Scan(camera, forKey = true))
    }

    /** A code read on the check's Scan: the key's QR asks for its passphrase; anything else is not this vault's key. */
    private fun scannedForCheck(text: String) {
        stopCamera()
        if (!inKeyScreens) { done(); return }
        if (com.vulti.engine.Emergency.isKey(text)) {
            checkQr = text.trim()
            show(Screen.CheckKey(askPassphrase = true))
        } else {
            checkQr = null
            show(Screen.CheckKey(picture = checkingPicture))
            formError = tr("That isn't this vault's key")
            publish()
        }
    }

    /** [key] against this computer's share; a pass clears the flag and ends the key screens. */
    private fun checkKey(key: uniffi.vulti_ffi.EmergencyKey) {
        restoreRead?.let { if (it.head != null) { restoreWith(it, key); return } }
        alone?.let { checkOne(it, key); return }
        newKeys?.let { checkNewKeys(it, key); return }
        val v = vault
        // The guest of a two-device setup checks with the engine's check, the host with KeyFlag.
        val c = keyCheck
        if (v == null && c == null) { key.destroy(); return }
        val link = pictureLink
        val by = platform.deviceName
        io.execute {
            val line = try {
                if (c != null) c.check(key) else KeyFlag.check(v!!.slot, key)
                // A picture key's check passed: the other devices are told, before the key screens end.
                if (link != null && key.isHidden()) try { link.keyChecked(by) } catch (_: Exception) {}
                null
            } catch (e: com.vulti.engine.NotThisVaultKeyException) {
                tr("That isn't this vault's key")
            } catch (e: Exception) {
                warn("key check", e)
                tr("That isn't this vault's key")
            } finally {
                key.destroy()
            }
            onMain {
                if (vault !== v || keyCheck !== c || screen !is Screen.CheckKey) return@onMain
                if (line != null) { formError(line); return@onMain }
                stack.clear()
                show(Screen.Result(true, tr("Emergency key checked"), tr("Your vault is ready")))
            }
        }
    }

    // ------------------------------------------------------------ scan: guest

    override fun startScan() = onMain {
        begin()
        stack.clear()
        stopCamera()
        // The camera opens on its own thread: a Windows camera can take a
        // second or more. Most answers (no camera, a V4L2 one) come well
        // within CAMERA_WAIT_MS and the screen is right at once; a slower one
        // shows the preview's spinner, and falls back to picture and paste if
        // it fails after all (cameraGone).
        val opened = CompletableFuture<Boolean>()
        startCamera(opened)
        val camera = try {
            opened.get(CAMERA_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            true
        } catch (e: Exception) {
            false
        }
        show(Screen.Scan(camera))
    }

    /** Take Photo: the camera, without reading codes; the shutter takes its latest frame. */
    override fun startPhoto() = onMain {
        if (vault == null) return@onMain
        stopCamera()
        val opened = CompletableFuture<Boolean>()
        startCamera(opened, codes = false)
        val camera = try {
            opened.get(CAMERA_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            true
        } catch (e: Exception) {
            false
        }
        push(Screen.TakePhoto(camera))
    }

    /**
     * The shutter: the frame becomes a JPEG with no metadata, at most 4096
     * pixels on its longest side, quality 0.85 (APP-UI.md "Photos"), in
     * memory only, and opens the file form as a picked file does.
     */
    override fun takePhoto() = onMain {
        val v = vault ?: return@onMain
        if (screen !is Screen.TakePhoto) return@onMain
        val frame = _camera.value ?: return@onMain
        stopCamera()
        io.execute {
            val jpeg = try { photoJpeg(frame) } catch (e: Exception) { warn("photo", e); null }
            onMain {
                if (vault !== v || screen !is Screen.TakePhoto) return@onMain
                if (jpeg == null) { error = tr("The photo could not be taken"); publish(); return@onMain }
                val name = com.vulti.engine.PhotoClean.name()
                show(Screen.AddFile(name, jpeg.size.toLong(), tooLarge = jpeg.size.toLong() > maxFileSize().toLong()))
                picked = Picked(name, com.vulti.engine.PhotoClean.MIME, jpeg)
            }
        }
    }

    private fun startCamera(opened: CompletableFuture<Boolean>, codes: Boolean = true) {
        val t = Thread({
            val me = Thread.currentThread()
            val cam = try { platform.openCamera() } catch (e: Exception) { warn("camera", e); null }
            opened.complete(cam != null)
            var read = false
            if (cam != null) {
                var n = 0
                try {
                    while (!me.isInterrupted) {
                        val f = cam.frame() ?: continue
                        _camera.value = f
                        // Decoding every frame costs more than it finds.
                        if (codes && n++ % 3 == 0) QrCodes.decode(f)?.let { text -> read = true; scanned(text) }
                        if (read) break
                    }
                } catch (_: InterruptedException) {
                } catch (e: Exception) {
                    warn("camera", e)
                } finally {
                    try { cam.close() } catch (_: Exception) {}
                    _camera.value = null
                }
            }
            if (!read) cameraGone(me)
        }, "vulti-camera").apply { isDaemon = true }
        cameraThread = t
        t.start()
    }

    /** The camera did not open, or stopped by itself: Scan offers the picture and the clipboard only. */
    private fun cameraGone(t: Thread) = onMain {
        if (cameraThread !== t) return@onMain // stopped on purpose, or a newer camera
        cameraThread = null
        val s = screen
        if (s is Screen.Scan && s.camera) show(s.copy(camera = false))
        if (s is Screen.TakePhoto && s.camera) show(s.copy(camera = false))
    }

    private fun stopCamera() {
        cameraThread?.interrupt()
        cameraThread = null
    }

    /**
     * "Open picture…" (or a drop) on Scan: a picture of a code. Locked, it
     * may also be an emergency key picture, which the camera cannot read:
     * then "Emergency key", with no passphrase.
     */
    override fun scanImage(file: Path) {
        io.execute {
            val text = QrCodes.decode(file)
            if (text != null) { scanned(text); return@execute }
            val key = if (vault == null) try {
                (EmergencyImages.read(file) as? KeyRead.Picture)?.key
            } catch (e: Exception) { null } else null
            onMain {
                val s = screen
                when {
                    s !is Screen.Scan -> key?.destroy()
                    key != null && !s.forKey && vault == null -> showOpenKey(null, key)
                    else -> { key?.destroy(); formError = tr("No code in that picture"); publish() }
                }
            }
        }
    }

    override fun scanClipboard() {
        io.execute {
            val text = platform.clipboardText()?.trim()?.takeIf { it.isNotEmpty() }
            val image = if (text == null) try {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.imageFlavor) as? java.awt.Image
            } catch (e: Exception) { null } else null
            val decoded = text ?: image?.let { QrCodes.decode(toBuffered(it)) }
            if (decoded == null) onMain { if (screen is Screen.Scan) { formError = tr("No code on the clipboard"); publish() } }
            else scanned(decoded)
        }
    }

    private fun toBuffered(img: java.awt.Image): BufferedImage {
        if (img is BufferedImage) return img
        val b = BufferedImage(img.getWidth(null).coerceAtLeast(1), img.getHeight(null).coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
        b.createGraphics().apply { drawImage(img, 0, 0, null); dispose() }
        return b
    }

    /**
     * A code was read. It carries the vault's name; one user check ("Unlock
     * <vault>?", "Add vault <vault>?", "Add this device to <vault>?") finds
     * what that name opens here, and is the only question of the run.
     */
    override fun scanned(text: String) = onMain {
        val shown = screen
        if (shown !is Screen.Scan) return@onMain
        // This computer read a code: an ask to scan that was waiting is over, and any copy of it still on its way.
        scanWaiting = null
        scannedAt = System.currentTimeMillis()
        if (shown.forKey) { scannedForCheck(text); return@onMain }
        // An emergency key, not a device's code (docs/APP-UI.md "Opening with the emergency key").
        if (vault == null && try { com.vulti.engine.Emergency.isKey(text) } catch (e: Exception) { false }) {
            showOpenKey(text.trim(), null)
            return@onMain
        }
        // A browser's passkey sign-in code ("FIDO:/…"): only a phone's own
        // camera and system can answer it, over Bluetooth.
        if (text.trim().uppercase().startsWith("FIDO:/")) {
            show(Screen.Result(false, tr("That's a passkey sign-in code"),
                tr("Scan it with your phone's Camera app, then choose Vulti.")))
            return@onMain
        }
        val scan = try { readScan(text) } catch (e: Exception) { null }
        val setup = scan?.purpose == SessionPurpose.PAIR
        val joining = scan?.purpose == SessionPurpose.RESHARE
        val id = begin()
        stopCamera()
        if (scan == null) { show(Screen.Result(false, tr("Not a Vulti code"))); return@onMain }
        if (scan.purpose == SessionPurpose.SHARE) { joinShare(scan.qr, scan.tailcat, id); return@onMain }
        val question = when {
            setup -> tr("Add vault {0}?", scan.vaultName)
            joining -> tr("Add this device to {0}?", scan.vaultName)
            else -> tr("Unlock {0}?", scan.vaultName)
        }
        show(Screen.Busy(question))
        approve(question, id) {
            // Two vaults here: the code says which it opens (docs/APP-PROTOCOL.md "Finding the vault"), and
            // that home comes to the front. From (+) the run is the new home's alone.
            val across = twoHomes && addingHome == null && !setup
            var known = true
            val at = if (!across) vaults.locate(scan.vaultName) else {
                val found = homes.find(scan.vaultName, try { uniffi.vulti_ffi.readOffer(scan.qr).identity } catch (e: Exception) { null })
                known = found.known
                if (found.home !== homes.front) {
                    // Unlocking the other vault while one is open: the open one locks first, as Lock does.
                    val done = java.util.concurrent.CountDownLatch(1)
                    onMain {
                        try {
                            if (id == flow) { if (vault != null) closeVault(); quick.locked(); homes.bringToFront(found.home.number); found.home.quick.approved(); homeChanged() }
                        } finally { done.countDown() }
                    }
                    done.await()
                    // The code was the other vault's: this run goes on in it.
                    if (homes.front === found.home) pin.free(found.home)
                }
                found.at
            }
            when {
                // Add device with two vaults here: a code whose host neither vault's roster has is no rejoin.
                joining && across && !known -> { at.close(); show(Screen.Result(false, tr("Already set up")), id) }
                // One vault per computer: a new one only when it has neither a vault nor a decoy vault.
                // Add device on a computer that holds a vault goes to the engine, which goes on only for
                // this very vault (a new key share, the data kept) and otherwise ends with "Already set up".
                setup && !at.isEmpty -> { at.close(); show(Screen.Result(false, tr("Already set up")), id) }
                // Never while a vault is open here: its session would save the old share back.
                joining && !at.isEmpty && vault != null -> { at.close(); show(Screen.Result(false, tr("Already set up")), id) }
                !setup && !joining && !at.hasVault -> { at.close(); show(Screen.Result(false, tr("No vault on this device")), id) }
                else -> {
                    if (setup) show(Screen.Busy(tr("Finding other device")), id)
                    if (joining) show(Screen.Busy(tr("Finding your device")), id)
                    runEngine(id, at) { e -> e.answer(scan, at) }
                }
            }
        }
    }

    private fun engineListener(id: Int) = object : EngineListener {
        override fun onStage(stage: Stage) = show(when (stage) {
            Stage.WAITING_FOR_OTHER_PHONE -> Screen.Busy(tr("Paired"), tr("Now scan with your third device"), done = true)
            Stage.CREATING_VAULT -> Screen.Busy(tr("Creating vault"))
        }, id)
        override fun onFinding(device: String) = show(Screen.Busy(tr("Finding {0}", com.vulti.engine.shownDevice(device))), id)
        override fun onUnlocking(peerName: String) = show(Screen.Busy(tr("Unlocking with {0}", com.vulti.engine.shownDevice(peerName))), id)
        override fun onRenaming(newName: String) = show(Screen.Busy(tr("Renaming vault"), tr("New name: {0}", newName)), id)
        override fun onAdding(hostName: String) = show(Screen.Busy(tr("Adding a device"), tr("Now scan {0} with the new device", com.vulti.engine.shownDevice(hostName))), id)
        override fun onAddingCosigner(hostName: String) = show(Screen.Busy(tr("Adding a co-signer"), tr("Now answer on the co-signer")), id)
        override fun onAddingThisPhone() = show(Screen.Busy(tr("Adding this device")), id)
        override fun onMakingKey(hostName: String) = show(Screen.Busy(tr("Making an emergency key")), id)
        override fun onAddQr(step: Int, qr: String) = show(Screen.ShowCode(when {
            // The other device that has the vault scans first: its camera opens.
            step == 1 -> { if (!addingWithKey) askScan("add"); tr("Scan with your other device") }
            addingWithKey -> tr("Scan with the new device") // with the emergency key, the first code is skipped
            else -> tr("Now scan with the new device")
        }, qr), id)
        override fun onAddWorking() = show(Screen.Busy(tr("Adding the new device")), id)
        override fun onEmergencyQr(step: Int, qr: String) {
            askScan("export")
            show(Screen.ShowCode(if (step == 1) tr("Scan with your other device") else tr("Now scan with your third device"), qr), id)
        }
        override fun onEmergencyWorking() = show(Screen.Busy(tr("Making the emergency key")), id)
        override fun onQr(qr: String) { askScan("unlock"); show(Screen.ShowCode(tr("Scan with your other device"), qr), id) }
        override fun onGuestConnected() = show(Screen.Busy(tr("Approve on your other device")), id)
        override fun onShareAsk(name: String) = show(Screen.ShareAsk(name), id)
        override fun onShareApproval() = shareApproval(id)
        override fun onJoin(progress: com.vulti.engine.JoinProgress) = showJoin(progress, id)
    }

    /**
     * Share guest: the package arrived; one user check ("Get shared logins?")
     * covers opening it and building the quick store. Asked again by the
     * engine if that window has passed meanwhile.
     */
    private fun shareApproval(id: Int) {
        val e = engine
        auth.execute {
            if (id != flow) { e?.approveShare(false); return@execute }
            val ok = keyProblem == null && verify(tr("Get shared logins?"))
            if (ok) try {
                openKeyWindow()
            } catch (t: Exception) {
                warn("approved", t)
            }
            e?.approveShare(ok)
        }
    }

    /**
     * An engine run of flow [id] on the worker thread, and what its outcome
     * shows. [at] is the engine's from here. [shareHost]: Show share code,
     * whose code and Don't differ from the other runs'.
     */
    private fun runEngine(id: Int, at: Located?, shareHost: Boolean = false, body: (Engine) -> Outcome) {
        worker.execute {
            val outcome = if (id != flow) { at?.close(); Outcome.Cancelled } else try {
                qrRunning(true)
                body(newEngine(id, if (shareHost) shareHostListener(id) else engineListener(id)))
            } catch (t: Throwable) {
                warn("engine", t)
                at?.close()
                Outcome.Failed(if (t is VultiException.DeviceKey) "not approved" else "failed")
            } finally {
                cancelRun = null
                engine = null
                qrRunning(false)
            }
            val member = try { vaults.membership() } catch (_: Exception) { null }
            val shared = vaults.hasShared
            if (outcome is Outcome.SharedBy) prefs.set(memberUpdatedKey(), System.currentTimeMillis())
            if (member == null) prefs.set(memberUpdatedKey(), null)
            // A main vault or a membership may have come or gone; an unlock took in the inbox.
            auto { it.refresh() }
            io.execute { checkReminder() }
            log.info("outcome: $outcome")
            onMain {
                // (A run of a home that is gone meanwhile says nothing of the one that acts now.)
                if (pinLive()) { hasMain = anyVault(hasMain); membership = member; sharedContent = shared }
                if (id != flow) {
                    // Cancelled or moved on meanwhile: nothing stays unlocked.
                    if (outcome is Outcome.Unlocked) { outcome.link.bye(); outcome.vault.lock() }
                    if (outcome is Outcome.SetupDone) { outcome.emergency?.destroy(); outcome.picture?.destroy(); outcome.check?.close(); outcome.vault?.lock(); outcome.link?.close() }
                    if (outcome is Outcome.SetupHosted) outcome.link?.close()
                    if (outcome is Outcome.EmergencyKeyMade) outcome.check?.close()
                    if (outcome is Outcome.AddedDevice) { outcome.key?.destroy(); outcome.check?.close() }
                    if (outcome is Outcome.AddedHere) { outcome.key?.destroy(); outcome.check?.close() }
                    if (outcome is Outcome.EmergencyPictureMade) { outcome.check?.close(); outcome.picture.destroy(); outcome.link?.close() }
                    openedBy(outcome)?.lock()
                    publish()
                    return@onMain
                }
                // The share host goes back to where Show share code was; everything else starts over.
                val back = if (shareHost) stack.lastOrNull() else null
                stack.clear()
                val withKey = addingWithKey
                val toTwo = addingToTwo
                val toOne = addingToOne
                addingWithKey = false
                addingToTwo = false
                addingToOne = false
                // Added to a one-device vault (SPEC.md 6.27): a two-device vault now, with a new emergency key,
                // shown here and on the new device, as at the end of a two-device setup.
                // A run that paired this computer with others ends unlocked (APP-PROTOCOL.md "Ending unlocked"):
                // the list, or the key screens first, whose Done goes to the list.
                val opened = openedBy(outcome)
                if (opened != null) {
                    enterUnlocked(opened, null, id)
                    if (vault !== opened) {
                        newKeyOf(outcome)?.destroy(); newCheckOf(outcome)?.close()
                        if (outcome is Outcome.EmergencyKeyMade) outcome.check?.close()
                        if (outcome is Outcome.EmergencyPictureMade) { outcome.check?.close(); outcome.picture.destroy(); outcome.link?.close() }
                        return@onMain
                    }
                }
                val addedKey = newKeyOf(outcome)
                if (addedKey != null) { showAddedKey(addedKey, newCheckOf(outcome)!!); return@onMain }
                if (opened != null && (outcome is Outcome.Added || outcome is Outcome.AddedDevice || outcome is Outcome.AddedHere ||
                        outcome is Outcome.Renamed)) {
                    newCheckOf(outcome)?.close()
                    return@onMain
                }
                when (outcome) {
                    // The picture ends ticked, its bar full.
                    is Outcome.SharedWith -> {
                        val p = sendProgress
                        if (p != null) show(Screen.Sharing(p.copy(step = com.vulti.engine.ShareProgress.Step.RECEIVING, done = p.total),
                            true, tr("Shared with {0}", outcome.name)))
                        else show(Screen.Result(true, tr("Shared with {0}", outcome.name)))
                    }
                    is Outcome.SharedBy -> show(Screen.Result(true, if (outcome.updated) tr("Updated") else tr("Shared by {0}", outcome.from)))
                    Outcome.NotShared -> show(Screen.Result(false, tr("Not shared")))
                    // The computer has no vault now: the line once, on the home.
                    Outcome.NoLongerShared -> show(Screen.Home(note = tr("No longer shared")))
                    // Only on a phone with a watch.
                    is Outcome.UnlockedWithWatch, is Outcome.WatchAdded -> home()
                    // One-device setup and new keys (SPEC.md 6.27) are the phone's; never started here.
                    is Outcome.AlonePrepared, is Outcome.NewKeysMade, is Outcome.RestorePrepared -> show(resting())
                    is Outcome.Unlocked -> enterUnlocked(outcome.vault, outcome.link, id)
                    // Show code from the open vault: a new link beside any other, the list again.
                    is Outcome.Linked -> {
                        val v = vault
                        if (v == null) outcome.link.bye() else {
                            if (link?.linked == true) autoLinks.add(outcome.link) else link = outcome.link
                            watchLink(v, outcome.link)
                            outcome.link.start()
                        }
                        show(resting())
                    }
                    is Outcome.SetupDone -> {
                        val key = outcome.emergency
                        val check = outcome.check
                        val opened = outcome.vault
                        if (key != null && check != null && opened != null) {
                            // Two devices: its own share and the key's opened the vault here, as on the
                            // host (no link, no emergency line); then this computer shows the key too.
                            enterUnlocked(opened, null, id)
                            if (vault !== opened) { key.destroy(); outcome.picture?.destroy(); check.close(); outcome.link?.close(); return@onMain }
                            emergencyShare = key
                            keyCheck = check
                            // The picture key the host made, should the user pick a picture here; the connection
                            // to the host stays open through the key screens ("The picture on every device").
                            hiddenKey = outcome.picture
                            outcome.link?.let { startKeyLink(EngineKeyLink(it), setup = true, hostName = null) }
                            show(Screen.KeyForm)
                        } else if (key == null && opened != null && !outcome.twoDevices) {
                            // Three devices: the host's partial and this computer's opened the vault
                            // here, as on the host (no link): straight to the list.
                            check?.close()
                            outcome.link?.close()
                            enterUnlocked(opened, null, id)
                        } else {
                            key?.destroy(); outcome.picture?.destroy(); check?.close(); opened?.lock(); outcome.link?.close()
                            // An older host keeps the key to itself.
                            show(Screen.Result(true, tr("Vault created"),
                                if (outcome.twoDevices && key == null) tr("Finish on your other device: save the emergency key") else null))
                        }
                    }
                    // The engine's setup host is the phones'; this computer hosts setup itself (SetupHost).
                    is Outcome.SetupHosted -> { outcome.emergency?.destroy(); outcome.check?.close(); outcome.link?.close(); outcome.vault.lock(); show(resting()) }
                    // This computer stays locked; the new name is on this screen only, until Done.
                    is Outcome.Renamed -> show(Screen.Result(true, tr("Renamed"), tr("Unlock with {0} from now on", outcome.newName)))
                    is Outcome.CosignerAdded -> show(Screen.Result(true, tr("{0} is a co-signer", outcome.name)))
                    is Outcome.Added, is Outcome.AddedDevice -> show(Screen.Result(true, tr("Device added"), when {
                        withKey && toOne -> tr("Your old code and key no longer open the vault")
                        // A two-device vault has its two devices again: the next export makes its key.
                        withKey && toTwo -> tr("Now export a new emergency key with both devices")
                        withKey -> tr("Add your third device the same way, then export a new emergency key")
                        toTwo -> tr("Your vault now has three devices. Export a new emergency key if you want one")
                        else -> tr("Your lost device can no longer unlock the vault")
                    }))
                    is Outcome.AddedHere -> show(Screen.Result(true, tr("Device added"), tr("Unlock with one of your devices to bring your passwords over")))
                    // Don't, on the share host: back to the vault.
                    is Outcome.Denied -> if (back != null && vault != null) { stack.addLast(Screen.VaultList); show(back) } else show(Screen.Result(false, tr("Denied")))
                    // Export emergency key from another device: this computer was one of the three.
                    Outcome.EmergencyMade -> show(Screen.Result(true, tr("Emergency key made")))
                    // Export from another device, which handed over the key: shown here too.
                    // Hosted here: the same, and in a two-device vault the check after it.
                    is Outcome.EmergencyKeyMade -> showHandedKey(outcome.qr, null, outcome.check, unconfirmed = outcome.unconfirmedLine)
                    is Outcome.EmergencyPictureMade -> showHandedKey(null, outcome.picture, outcome.check, outcome.link, outcome.unconfirmedLine)
                    is Outcome.Recovered -> { outcome.vault.lock(); show(resting()) }
                    is Outcome.Cancelled -> show(resting())
                    is Outcome.Failed -> {
                        // A share that got as far as the picture stays on it, red at its step.
                        val p = if (shareHost) sendProgress else null
                        if (p != null) show(Screen.Sharing(p, false, failureLine(outcome.reason)))
                        else show(Screen.Result(false, failureLine(outcome.reason)))
                    }
                }
            }
        }
    }

    /** The vault a run opened here at its end (APP-PROTOCOL.md "Ending unlocked"); null: left locked. */
    private fun openedBy(o: Outcome): VaultSession? = when (o) {
        is Outcome.Added -> o.vault
        is Outcome.AddedDevice -> o.vault
        is Outcome.AddedHere -> o.vault
        is Outcome.Renamed -> o.vault
        is Outcome.EmergencyKeyMade -> o.vault
        is Outcome.EmergencyPictureMade -> o.vault
        else -> null
    }

    private fun newKeyOf(o: Outcome): uniffi.vulti_ffi.KeyShare? = when (o) {
        is Outcome.AddedDevice -> o.key?.takeIf { o.check != null }
        is Outcome.AddedHere -> o.key?.takeIf { o.check != null }
        else -> null
    }
    private fun newCheckOf(o: Outcome): com.vulti.engine.KeyCheck? = when (o) {
        is Outcome.AddedDevice -> o.check
        is Outcome.AddedHere -> o.check
        else -> null
    }

    /** Add device to a one-device vault: "Make an emergency key", a QR code only (no picture key was made), ending with the check. */
    private fun showAddedKey(key: uniffi.vulti_ffi.KeyShare, check: com.vulti.engine.KeyCheck) {
        dropKey()
        emergencyShare = key
        keyCheck = check
        show(Screen.KeyForm)
    }

    // ------------------------------------------------------------ unlocked

    /** The vault is open here: as the unlock host with [link], or straight after setup without one. */
    /** Whether this computer can join Wi-Fi (NetworkManager may start later): at start and at each unlock, off the main thread. */
    private fun checkWifi() = io.execute {
        val w = try { platform.wifi } catch (e: Throwable) { null }
        onMain { if (wifi !== w) { wifi = w; publish() } }
    }

    private fun enterUnlocked(session: VaultSession, l: Link?, id: Int) {
        if (id != flow || closed) { l?.bye(); session.lock(); return }
        checkWifi()
        vault = session
        openedAt = System.currentTimeMillis()
        link = l
        pill = Pill.ALL
        held = emptySet()
        // A one-device vault (SPEC.md 6.27): its lines, its backup reminder, its rename and new keys.
        openOne = try {
            session.slot.state?.share?.let { b -> val k = uniffi.vulti_ffi.KeyShare.fromBytes(b); try { k.isOneDevice() } finally { k.destroy() } } == true
        } catch (e: Exception) { false }
        backupLater = false
        autoBackupFailed = false
        val owner = folder?.let { FolderOwner(it, accountName, ownKey = { platform.deviceKey.publicKey }) }
        folderOwner = owner
        // A computer has one real vault, and it is the one Get, Add and the browser use.
        // Set before the first contents arrive, so the quick store is built from it.
        // A home's vault is the one in its real slot: its public bytes were written when it was saved
        // here, and an unlock never writes them for another vault. Only a home that has none yet (a
        // computer from before homes that was never marked) keeps them now; its roster beside it, so
        // this computer, locked, can find its own devices (automatic sync).
        if (!session.isDecoy) try { vaults.keepVaultIfNone(session.vaultBytes, session.slot.state?.roster) } catch (e: Exception) { warn("vault", e) }
        // Opened here: it is no longer a vault that was never opened on this computer ("Remove this vault" goes).
        // (Its decoy too: a button that outlived an unlock would say that what was opened was the decoy.)
        vaults.opened(); unopened = false
        session.homeHint = acting.number
        // A vault was saved in the home (+) made: it stays and comes to the front (its colour was picked first).
        addingHome?.let { a ->
            addingHome = null
            try { homes.keepNew(a) } catch (e: Exception) { warn("add vault", e) }
            homeChanged()
        }
        hasMain = anyVault(hasMain)
        // Every unlock, real or decoy, leaves the same trace in the files.
        io.execute { try { vaults.level() } catch (e: Exception) { warn("level", e) } }
        session.listeners.add(object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) {
                if (vault !== session) return
                refreshQuick(session)
                held = session.heldBlobs()
                refreshHealth(session)
                onMain { publish(); autoBackupCheck(session) }
                // Packages for other accounts follow every change (FolderOwner.keep saves only real changes).
                if (owner != null) io.execute { if (vault === session) { owner.keep(session); refreshAccounts(session) } }
            }
            override fun onBlobStored(id: String) {
                if (vault !== session) return
                held = session.heldBlobs()
                onMain { publish() }
                // A shared file's blob this computer lacked: now it goes into the folder for the accounts here.
                if (owner != null) io.execute { if (vault === session) owner.keep(session) }
            }
        })
        autoLinks.clear()
        if (l != null) {
            watchLink(session, l)
            l.start()
            // The list shows what this device holds at once; the first reconcile still waits for the other device.
            io.execute { if (vault === session) session.preview() }
            // No initial delta (the link dropped at once): show the list anyway.
            timers.schedule({ io.execute { if (vault === session) session.ensureReady() } }, config.firstContentsMs, TimeUnit.MILLISECONDS)
        } else {
            io.execute { if (vault === session) session.ensureReady() }
        }
        // Host for the vault's other devices and its phone members; the unlock's link counts as the link with its peer.
        auto { it.setUnlocked(session, l) }
        lastActivity = config.clock()
        stack.clear()
        show(Screen.VaultList)
        if (!prefs.bool("help.browsers")) { prefs.set("help.browsers", true); help = Help.BROWSERS; publish() }
        pendingCode?.let { pendingCode = null; push(Screen.AddCode(it)) }
        pendingDrops.takeIf { it.isNotEmpty() }?.let { pendingDrops = emptyList(); deliverDrops(it) }
    }

    /** A link of [session], the unlock's or automatic sync's: the status line, and this computer's sync record in the vault. */
    private fun watchLink(session: VaultSession, l: Link) {
        l.listeners.add(object : LinkListener {
            override fun onFetch(peerName: String, fetch: Link.Fetch?) = onMain { publish() }
            override fun onRoute(peerName: String) = onMain { publish() }
            override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                onMain { publish() }
                // Synced: this computer's record in the vault, for the other devices' Settings.
                val me = session.slot.state?.deviceId
                if (linked && syncedAtMs > 0 && me != null) io.execute {
                    if (vault === session) try { session.noteSynced(me, platform.deviceName, syncedAtMs / 1000) } catch (e: Exception) { warn("synced", e) }
                }
            }
        })
    }

    // ------------------------------------------------------- automatic sync

    private fun auto(body: (AutoSync) -> Unit) {
        if (closed) return
        try {
            autoExec.execute { try { body(autoSync) } catch (e: Exception) { warn("auto", e) } }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /** A QR session comes first: automatic connections wait while one runs. */
    private fun qrRunning(on: Boolean) {
        running = on
        // Its end ends any camera ask.
        if (!on) endScanAsk()
        // A (+) run that the user left for the home screen while it ran: its home is settled now that it has ended.
        if (!on) onMain { if (addingHome != null && vault == null && !pickingColour && screen is Screen.Home) show(screen) }
        auto { it.paused = on; if (!on) it.refresh() }
    }

    /** The `scan_ask` of the code on screen now, while the run lasts; the one this computer's camera opened for. */
    @Volatile private var scanAskId: String? = null
    private var scanOpenedFor: String? = null
    /**
     * An ask that came: its id, when its code went up, until when it may be
     * shown. Not taken if this device read a code since it went up, nor
     * (on the list) if the vault here was opened since: that scan, or that
     * unlock, was what it asked for, and a copy that came late by a slower
     * path (a relay dial, a resend) must not lock the vault again.
     */
    private data class ScanWait(val id: String, val began: Long, val until: Long, /** The home whose vault's device asks. */ val home: Int = 0)
    private var scanWaiting: ScanWait? = null
    /** When this device last read a code, and when its vault was last opened. */
    private var scannedAt = 0L
    private var openedAt = 0L

    /**
     * The camera opens for [scanWaiting] once this computer is at rest: the
     * locked home, at once; the list, after locking (an open vault does not
     * take a vault's code). Busy: looked at again every second while the
     * code may still be shown.
     */
    private fun scanWhenAtRest() {
        val w = scanWaiting ?: return
        if (System.currentTimeMillis() >= w.until) { scanWaiting = null; return }
        // A code was read here since it went up: that was the scan it asked for.
        if (scannedAt > w.began - 2_000) { scanWaiting = null; return }
        val now = screen
        val elsewhere = twoHomes && addingHome == null && w.home != homes.front.number && homes.home(w.home) != null
        val atRest = when {
            // (+) is in progress: the ask waits (the scanner would open in the new, empty home).
            addingHome != null || pickingColour -> false
            // An ask for the vault that is not in front waits until nothing of the front one is in progress.
            elsewhere && !atRest() -> false
            now is Screen.Home && now.found == null && vault == null -> true
            // Opened since it went up (that unlock was what it asked for): not locked again for it.
            now == Screen.VaultList && vault != null && !elsewhere && openedAt > w.began - 2_000 -> { scanWaiting = null; return }
            now == Screen.VaultList && vault != null -> { lockNow(); true }
            else -> false
        }
        if (atRest) {
            scanWaiting = null
            // An ask for the vault that is not in front: that one comes to the front, then the camera.
            if (elsewhere) { quick.locked(); homes.bringToFront(w.home); homeChanged() }
            scanOpenedFor = w.id; startScan(); return
        }
        try { timers.schedule({ onMain { if (scanWaiting?.id == w.id) scanWhenAtRest() } }, 1, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
    }

    /**
     * A code for another of the vault's devices to scan is on screen
     * ([purpose]: unlock, rename, add, export): the vault's other devices
     * open their camera (`scan_ask`), once per run.
     */
    private fun askScan(purpose: String) {
        if (scanAskId != null) return
        scanAskId = ""
        auto { scanAskId = it.scanAsk(purpose, platform.deviceName) }
    }

    private fun endScanAsk() {
        auto { s -> scanAskId?.takeIf { it.isNotEmpty() }?.let { s.scanAskEnd(it) }; scanAskId = null }
    }

    /** Never a prompt, a sound or a notification: only what the screens show anyway. */
    private val autoListener = object : AutoSyncListener {
        /** On the automatic-sync thread, before the link starts: listen now, show it on the model thread. */
        override fun onLink(link: Link) {
            val v = vault
            if (v == null) { link.bye(); return }
            watchLink(v, link)
            autoLinks.add(link)
            onMain { publish() }
        }
        /** Locked, with a device of the vault: its saves were taken (the reminder may go); the next Get uses the package. */
        override fun onDeviceSynced(home: Int, atMs: Long) {
            io.execute { checkReminder() }
            // The host took the inbox, notes and all: the label follows.
            refreshUnsynced()
        }
        /** Another device of the vault did a Get: its piece of a code, for the 2FA ask. */
        override fun onCodePiece(home: Int, host: String, username: String, piece: Totp, backId: String?) {
            // An overlay over any screen (SPEC.md 6.23): it stays until Show code or Done.
            // [backId]: a code field waits on that device, so it is Send code and Deny.
            onMain {
                // Acknowledged by the home that took the piece, never by the one in front.
                codePiece?.let { old -> if (old.host != host || old.username != username || old.home != home) auto { it.codeShown(old.host, old.username, old.home) } }
                codePiece = CodePiece(host, username, piece, System.currentTimeMillis(), backId, home)
                codeAsk = CodeAskState(host, username, cvv = piece.fixed, back = backId != null, home = home)
                publish()
            }
        }
        /** A piece shown for one vault was the other's (it first came with no mark): it is no longer shown for that one. */
        override fun onCodePieceGone(home: Int, host: String, username: String, id: String) = onMain {
            val p = codePiece
            if (p != null && p.home == home && p.backId == id && p.host == host && p.username == username) { codeAsk = null; codePiece = null; publish() }
        }
        // A member's ask for a code (SPEC.md 6.30): an overlay over any screen, first.
        override fun onCodeAsk(ask: com.vulti.engine.MemberAsk) = onMain { asksHere[askKey(ask)] = ask; nextAsk() }
        override fun onCodeAskPiece(ask: com.vulti.engine.MemberAsk, piece: Totp) = onMain { asksHere[askKey(ask)] = ask; nextAsk() }
        override fun onCodeAskDone(home: Int, id: String) = onMain {
            asksHere.remove(home to id); askSent.remove(home to id)
            // Answered on another device: it closes here, also after this device sent its piece.
            if (memberAsk?.ask?.let { askKey(it) } == home to id) { memberAsk = null; nextAsk() }
        }
        override fun onCodeAnswer(ask: com.vulti.engine.MyAsk) = onMain { publish() }
        // A bot asks for logins (SPEC.md 6.33): an overlay over any screen, after the code asks.
        override fun onLoginAsk(ask: com.vulti.engine.LoginAsk) = onMain { nextLoginAsk() }
        override fun onLoginAskDone(id: String) = onMain {
            loginSetAside.remove(id)
            // Answered on another device, replaced, or ran out.
            val shown = loginAsk
            if (shown?.ask?.id == id && !shown.allowing) loginAsk = null
            nextLoginAsk()
        }
        override fun onLoginGrants() = onMain { publish() }
        override fun onLockedLoginAsks() = onMain { nextLockedAsk() }
        // Another device of the vault shows a code for this one (APP-PROTOCOL.md
        // "Opening the camera on the other devices"): at rest, the camera opens.
        override fun onScanAsk(home: Int, id: String, purpose: String, by: String, left: Int) = onMain {
            val until = System.currentTimeMillis() + left * 1000L
            scanWaiting = ScanWait(id, until - com.vulti.engine.ASK_MS, until, home)
            scanWhenAtRest()
        }
        override fun onScanAskEnd(id: String) = onMain {
            if (scanWaiting?.id == id) scanWaiting = null
            if (scanOpenedFor == id && screen is Screen.Scan) { stopCamera(); home() }
            if (scanOpenedFor == id) scanOpenedFor = null
        }
        /** A member: "Updated <time>", whether or not anything changed. */
        // Each says whose home it is: the other vault's news never stamps or clears what the one in front shows.
        override fun onMemberUpdated(home: Int, atMs: Long) {
            prefs.set(memberUpdatedKey(home), atMs)
            refreshUnsynced() // the owner took this member's saves
            onMain { publish() }
        }
        override fun onNoLongerShared(home: Int) {
            prefs.set(memberUpdatedKey(home), null)
            if (home != homes.front.number) { refreshUnsynced(); return }
            io.execute {
                val main = anyVault()
                val shared = vaults.hasShared
                onMain {
                    membership = null
                    hasMain = main
                    sharedContent = shared
                    if (vault == null && screen is Screen.Home) show(Screen.Home(note = tr("No longer shared"))) else publish()
                }
            }
        }
    }

    // ------------------------------------------------------- daily reminder

    /**
     * Shows the reminder if Reminder.decide says so, removes it once nothing
     * waits (or the setting is off). On the io thread. Reads the inbox's
     * files only: no key, no approval.
     */
    private fun checkReminder() {
        if (closed) return
        val on = prefs.bool(Reminder.PREF, true)
        // Every home counted: one notification with the sum.
        val saves = if (on) try { DesktopHomes.unsyncedSaves(homeFiles.root) } catch (e: Exception) { emptyList() } else emptyList()
        val now = config.clock()
        val d = Reminder.decide(saves, now, prefs.long(Reminder.FIRED, 0))
        if (d.nextAtMs == null) {
            if (reminderShown) {
                reminderShown = false
                try { platform.clearReminder() } catch (e: Exception) { warn("reminder", e) }
            }
            return
        }
        if (!d.fire) return
        prefs.set(Reminder.FIRED, now)
        reminderShown = true
        try {
            platform.showReminder(Reminder.text(saves.size), onOpen = { raise() }, onClosed = { reminderShown = false })
        } catch (e: Exception) {
            warn("reminder", e)
        }
    }

    /** Tests: the reminder's check now, as the minute's tick would do it. */
    internal fun reminderCheckNow() = io.execute { checkReminder() }

    /** iroh is in this build and this model connects beyond the local network: Settings shows the trial. */
    private val irohBuilt: Boolean by lazy { config.engine.tailcat && com.vulti.engine.Iroh.available }

    override fun setIrohTrial(on: Boolean) {
        io.execute {
            prefs.set(IrohTrial.OFF, if (on) null else true)
            onMain { publish() }
        }
    }

    override fun setRemindUnsynced(on: Boolean) {
        io.execute {
            prefs.set(Reminder.PREF, on)
            checkReminder()
            onMain { publish() }
        }
    }

    /** The quick store of the home [s] was opened in. */
    private fun quickOf(s: VaultSession): QuickTier = homes.home(s.home)?.quick ?: quick

    /** After every reconcile: what the quick store should hold, and the rebuild if an approval allows it. */
    private fun refreshQuick(session: VaultSession) {
        if (!session.ready || session.isDecoy) return
        // (Called on the link's thread too: the store is the session's own home's, whatever is in front by now.)
        val quick = quickOf(session)
        // Only the main vault feeds the quick store; QuickTier ignores any other.
        try { quick.noteEntries(session.vaultBytes, session.contents.entries, session) } catch (e: Exception) { return }
        io.execute {
            try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
            // An unlock, or uses another device wrote: this device's Recent into the vault where it has more.
            try { session.shareRecent() } catch (e: Exception) {}
        }
    }

    // ------------------------------------------------------- password health

    /**
     * After every change of contents (any thread): the report again, and with
     * the breach check on, the prefixes not asked for yet, off the model
     * thread. A failed fetch leaves the check incomplete, which Health shows.
     */
    private fun refreshHealth(v: VaultSession) {
        if (vault !== v) return
        // A bot's ask-first logins say "breached" too (SPEC.md 6.33).
        v.breachRanges = { health.ranges() }
        val entries = v.contents.entries
        healthReport = try { health.report(entries, v.contents.usage) } catch (e: Exception) { warn("health", e); null }
        if (!prefs.bool(BREACH_CHECK, false)) return
        try {
            healthIo.execute {
                if (vault !== v || !prefs.bool(BREACH_CHECK, false)) return@execute
                val got = try { health.check(entries) } catch (e: Exception) { false }
                if (got && vault === v) { healthReport = health.report(entries, v.contents.usage); onMain { publish() } }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    override fun setBreachCheck(on: Boolean) {
        io.execute {
            prefs.set(BREACH_CHECK, on)
            if (!on) health.clear()
            vault?.let { refreshHealth(it) }
            onMain { publish() }
        }
    }

    override fun openHealth() = onMain { if (vault != null) push(Screen.Health) }

    override fun retryBreachCheck() { io.execute { vault?.let { refreshHealth(it) }; onMain { publish() } } }

    /**
     * Open site, Change password on site, and a link in a note: a web or mail
     * address (`openSiteUrl` gives https://). A mail link opens with its
     * address alone: some mail programs attach a file that its query names.
     */
    override fun openSite(url: String) {
        var u = com.vulti.notes.NoteMarkdown.openable(url.trim()) ?: return
        if (u.startsWith("mailto:", ignoreCase = true)) u = u.substringBefore('?')
        try { (config.openUrl ?: platform::open)(u) } catch (e: Exception) { warn("open site", e) }
    }

    override fun openActivity() = onMain { if (vault != null) push(Screen.Activity) }

    // ---- Settings, About: the site's pages, locked or unlocked

    private val helpDir = platform.dataDir.resolve("help").toFile()
    /** The download, away from everything else (it can wait 15 s for a server). */
    private val helpIo = pin.executor(Executors.newSingleThreadExecutor(named("vulti-help")))
    private var docs = DocsState()
    private var docsLoading = false
    /** A newer copy came this run: no more downloads. */
    private var docsFresh = false

    override fun openDocs(kind: com.vulti.engine.HelpPages.Kind, topic: String?) = onMain {
        if (docs.help == null) com.vulti.engine.HelpPages.cached(helpDir)?.let { docs = DocsState(it) }
        push(Screen.Docs(kind, topic))
        loadDocs()
    }

    override fun reloadDocs() = onMain {
        docs = DocsState()
        publish()
        loadDocs()
    }

    private fun loadDocs() {
        if (docsLoading || docsFresh) return
        docsLoading = true
        helpIo.execute {
            val got = try { com.vulti.engine.HelpPages.download(helpDir) } catch (e: Exception) { warn("help", e); null }
            onMain {
                docsLoading = false
                if (got != null) { docsFresh = true; docs = DocsState(got) }
                else if (docs.help == null) docs = DocsState(failed = true)
                publish()
            }
        }
    }

    override fun openDetail(id: String) = onMain { if (vault != null) push(Screen.Detail(id)) }
    override fun openSitePage(host: String) = onMain { if (vault != null) push(Screen.Site(host)) }
    override fun openEdit(id: String?) = onMain { if (vault != null) push(Screen.Edit(id)) }
    override fun openPending() = onMain { if (vault != null) push(Screen.Pending) }
    override fun openSettings() = onMain { if (vault != null) push(Screen.Settings) }
    override fun openRename() = onMain { if (vault != null) push(Screen.Rename) }

    override fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                           loginPage: String, secondFactor: uniffi.vulti_ffi.SecondFactor?, label: String?, altSites: String?) = onMain {
        val v = vault ?: return@onMain
        // A new login is kept without a leading "www."; an edit keeps its site as typed.
        val host = siteToHost(site)?.let { if (id == null) withoutWww(it) else it } ?: run { formError(tr("Not a site")); return@onMain }
        // The login page: only what normalizeLoginUrl keeps (SPEC.md 6.20); nothing removes it.
        val page = loginPage.trim().takeIf { it.isNotEmpty() }?.let { try { normalizeLoginUrl(it, host) } catch (e: Exception) { null } }
        val form = screen as? Screen.Edit
        val fromBrowser = form?.fromBrowser == true && form.id == null
        val alsoForMain = id == null && saveToMain
        io.execute {
            try {
                // Save never uses the decoy vault: the login also waits for the main vault (no key needed).
                if (alsoForMain) try { this.quick.saveForMain(host, username, password) } catch (e: Exception) {}
                val old = id?.let { v.entry(it) }
                // Edit's Alternate sites as typed (SPEC.md 6.32); null keeps the login's own.
                val saved = if (old != null) v.edit(old, host, username, password, notes, quick, totp, page, secondFactor, label ?: old.label,
                    altSites?.let { com.vulti.engine.altSitesTyped(it, host) } ?: old.altHosts)
                else v.add(host, username, password, notes, quick, totp, page, secondFactor, label ?: "")
                onMain {
                    if (vault !== v) return@onMain
                    if (fromBrowser) answerBrowser(true)
                    stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id))
                }
            } catch (e: Exception) {
                warn("save", e)
                formError(tr("Not saved"))
            }
        }
    }

    // ------------------------------------------------------------- items
    // APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys": unlocked only, never in the quick store.

    override fun openAddItem(kind: String, preset: Map<String, String>) = onMain {
        if (vault != null && com.vulti.engine.Items.kind(kind) != null) push(Screen.Edit(null, kind = kind, preset = preset))
    }

    override fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String) = onMain {
        val v = vault ?: return@onMain
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val saved = if (old != null) v.editItem(old, title, fields, notes) else v.addItem(kind, title, fields, notes)
                onMain { if (vault === v) { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
            } catch (e: Exception) {
                warn("save item", e)
                formError(tr("Not saved"))
            }
        }
    }

    // ------------------------------------------------------------- notes (APP-UI.md "Notes")

    override fun saveNote(id: String?, title: String, text: String, saved: (String) -> Unit) {
        val v = vault ?: return
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val e = if (old != null) v.editItem(old, title, old.item?.fields ?: emptyMap(), text)
                else v.addItem("note", title, emptyMap(), text, addFolder)
                onMain { if (vault === v) saved(e.id) }
            } catch (e: Exception) {
                warn("save note", e)
            }
        }
    }

    /**
     * A card's or ID's Save (APP-UI.md "Scan card and Scan ID"): each new photo
     * becomes a photo file entry (core `photo_label`: "AJ Driver's licence NT photo", folder "Scans")
     * before the item that names it; the item's `photos` field lists the kept
     * and new ids; a photo it no longer keeps is deleted.
     */
    override fun saveItemPhotos(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                                kept: List<String>, added: List<ByteArray>) = onMain {
        val v = vault ?: return@onMain
        io.execute {
            try {
                val old = id?.let { v.entry(it) }
                val label = uniffi.vulti_ffi.itemPhotoLabel(uniffi.vulti_ffi.Item(kind, title.trim(), fields.filterValues { it.isNotEmpty() }))
                val at = System.currentTimeMillis()
                val newIds = added.mapIndexed { i, jpeg ->
                    v.addFile(label, com.vulti.engine.PhotoClean.name(at, i), com.vulti.engine.PhotoClean.MIME, jpeg, "", SCANS).id
                }
                val ids = kept + newIds
                // "" removes the field: an edit would otherwise keep the old one as a field the kind does not list.
                val photos = uniffi.vulti_ffi.itemWithPhotos(uniffi.vulti_ffi.Item(kind, "", emptyMap()), ids).fields[PHOTOS] ?: ""
                val all = fields - PHOTOS + (PHOTOS to photos)
                val saved = if (old != null) v.editItem(old, title, all, notes) else v.addItem(kind, title, all, notes)
                val dropped = old?.item?.let { uniffi.vulti_ffi.itemPhotos(it) }.orEmpty().filter { it !in ids }
                deletePhotos(v, dropped)
                onMain { if (vault === v) { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
            } catch (e: Exception) {
                warn("save item", e)
                formError(tr("Not saved"))
            }
        }
    }

    override fun deleteQuietly(ids: List<String>) {
        val v = vault ?: return
        if (ids.isEmpty()) return
        io.execute { ids.forEach { id -> try { v.entry(id)?.let { v.delete(it) } } catch (e: Exception) { warn("delete", e) } } }
    }

    override fun notePicture(id: String, done: (ByteArray?) -> Unit) {
        val v = vault ?: return done(null)
        val e = v.entry(id)?.takeIf { it.file != null } ?: return done(null)
        io.execute {
            val bytes = try { v.readFile(e) } catch (x: Exception) { null }
            onMain { if (vault === v) done(bytes) }
        }
    }

    override fun addNotePicture(file: java.nio.file.Path, done: (String) -> Unit) {
        val v = vault ?: return
        io.execute {
            try {
                val jpeg = notePictureJpeg(file) ?: run { formError(tr("Not a picture")); return@execute }
                val name = "Photo " + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")) + ".jpg"
                val e = v.addFile("", name, "image/jpeg", jpeg, "", com.vulti.notes.NoteMarkdown.PICTURE_FOLDER)
                onMain { if (vault === v) done(e.id) }
            } catch (e: Exception) {
                warn("note picture", e)
            }
        }
    }

    /** The picture's pixels only, as a JPEG at most 2048 px on its longest side: no EXIF, GPS or other metadata. */
    private fun notePictureJpeg(file: java.nio.file.Path): ByteArray? {
        if (java.nio.file.Files.size(file) > 64L * 1024 * 1024) return null
        val src = java.nio.file.Files.newInputStream(file).use { javax.imageio.ImageIO.read(it) } ?: return null
        val scale = minOf(1.0, 2048.0 / maxOf(src.width, src.height))
        val w = maxOf(1, (src.width * scale).toInt())
        val h = maxOf(1, (src.height * scale).toInt())
        val out = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.color = java.awt.Color.WHITE
        g.fillRect(0, 0, w, h)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        val bytes = java.io.ByteArrayOutputStream()
        val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
        val param = writer.defaultWriteParam.apply {
            compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
            compressionQuality = 0.85f
        }
        javax.imageio.ImageIO.createImageOutputStream(bytes).use { s ->
            writer.output = s
            writer.write(null, javax.imageio.IIOImage(out, null, null), param)
        }
        writer.dispose()
        return bytes.toByteArray()
    }

    /** The photo file entries among [ids] (only files: the field names nothing else). */
    private fun deletePhotos(v: VaultSession, ids: List<String>) {
        for (pid in ids) {
            try { v.entry(pid)?.takeIf { it.file != null && !it.deleted }?.let { v.delete(it) } } catch (e: Exception) { warn("delete photo", e) }
        }
    }

    override fun photoBytes(id: String, done: (ByteArray?) -> Unit) {
        val v = vault ?: return done(null)
        io.execute {
            val bytes = try {
                v.entry(id)?.takeIf { it.file != null && !it.deleted && v.hasFile(it) }?.let { v.readFile(it) }
            } catch (e: Exception) { null }
            done(bytes)
        }
    }

    // ------------------------------------------------------------- files

    override fun filePicked(file: Path) {
        // Locked (the locked home's "+", File): the locked file form, saved into the inbox.
        val v = vault ?: run { onMain { if (vault == null && hasMain && ownVault) lockedForm(file) }; return }
        io.execute {
            val name = fileName(file)
            val max = maxFileSize().toLong()
            val size = try { Files.size(file) } catch (e: Exception) { null }
            if (size != null && size > max) { onMain { if (vault === v) push(Screen.AddFile(name, size, tooLarge = true)) }; return@execute }
            val bytes = try {
                Files.newInputStream(file).use { input ->
                    // Read at most one byte more than allowed: the size may have changed since.
                    val out = java.io.ByteArrayOutputStream((size ?: 65536L).toInt().coerceIn(0, max.toInt()))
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
                warn("pick", e)
                null
            }
            val mime = mimeOf(name, file)
            onMain {
                if (vault !== v) return@onMain
                when {
                    bytes == null -> { error = tr("That file could not be read"); publish() }
                    bytes.size > max -> push(Screen.AddFile(name, bytes.size.toLong(), tooLarge = true))
                    else -> { push(Screen.AddFile(name, bytes.size.toLong())); picked = Picked(name, mime, bytes) }
                }
            }
        }
    }

    private fun fileName(file: Path) = file.fileName?.toString()?.takeIf { it.isNotBlank() } ?: "file"

    private fun mimeOf(name: String, file: Path): String =
        java.net.URLConnection.guessContentTypeFromName(name) ?: try { Files.probeContentType(file) } catch (e: Exception) { null } ?: ""

    /** Files dropped while locked on a device with no vault of its own. Paths only; read once a vault is open. */
    private var pendingDrops: List<DroppedFiles.Item> = emptyList()

    /**
     * Files (and folders: the files in them) dropped on the window.
     * Unlocked: one file on its own opens the file form; more are each
     * saved, a folder's under the folder the list shows. Locked with a
     * vault: one user check for the whole drop, then each is a locked save
     * in the inbox (an unsynced change). Locked with none: kept until unlock.
     */
    override fun filesDropped(files: List<Path>) = onMain {
        if (files.isEmpty()) return@onMain
        io.execute {
            val (items, skipped) = DroppedFiles.expand(files)
            onMain {
                when {
                    items.isEmpty() -> { error = tr("Nothing to add: the folder is empty"); publish() }
                    vault != null -> deliverDrops(items, skipped)
                    hasMain && items.size == 1 && items[0].folder.isEmpty() -> lockedForm(items[0].path)
                    hasMain -> lockedDrops(items, skipped)
                    else -> {
                        pendingDrops = items.take(MAX_DROP)
                        stack.clear()
                        show(Screen.Home(note = if (items.size > 1) tr("Unlock to add the files") else tr("Unlock to add the file")))
                    }
                }
            }
        }
    }

    /** One dropped file's bytes, or null when it is over the size limit. */
    private fun readDropped(file: Path): ByteArray? {
        val max = maxFileSize().toLong()
        if (Files.size(file) > max) return null
        return Files.readAllBytes(file).takeIf { it.size <= max }
    }

    private fun dropNote(saved: Int, skipped: Int, locked: Boolean): String {
        val line = if (locked) trn(saved, "{0} files saved. They join the vault at next unlock") else trn(saved, "{0} files added")
        if (skipped == 0) return line
        // Two sentences: the full stop between them is the language's own.
        return tr("{0}. {1}", line, trn(skipped, "{0} more left out: {1} at most at a time", DroppedFiles.LIMIT))
    }

    /**
     * One plain file dropped on the locked app: the Add form (Label, Notes),
     * as when unlocked. Save asks for the user check, then the inbox.
     */
    private fun lockedForm(file: Path) {
        val name = fileName(file)
        io.execute {
            val size = try { Files.size(file) } catch (e: Exception) { warn("drop", e); null }
            val bytes = if (size == null) null else try { readDropped(file) } catch (e: Exception) { warn("drop", e); null }
            val mime = mimeOf(name, file)
            onMain {
                if (vault != null) return@onMain
                when {
                    size == null -> { error = tr("That file could not be read"); publish() }
                    bytes == null -> push(Screen.AddFile(name, size, tooLarge = true, locked = true))
                    else -> { push(Screen.AddFile(name, bytes.size.toLong(), locked = true)); picked = Picked(name, mime, bytes) }
                }
            }
        }
    }

    /** Save on the locked Add form: the user check, then the file into the inbox. */
    private fun saveLockedForm(p: Picked, label: String, notes: String) {
        auth.execute {
            if (!verify(tr("Add {0}", p.name))) return@execute
            io.execute {
                try {
                    quick.saveLockedFile(p.name, p.mime, p.bytes, "", label, notes)
                    refreshUnsynced()
                    onMain { if (vault == null) { stack.clear(); show(Screen.Home(note = dropNote(1, 0, locked = true))) } }
                } catch (e: Exception) {
                    warn("locked file", e)
                    formError(tr("Not saved"))
                }
            }
        }
    }

    /** Locked, with a vault: the one user check, then each file into the inbox, read and saved in turn. */
    private fun lockedDrops(items: List<DroppedFiles.Item>, skipped: Int) {
        val reason = if (items.size == 1) tr("Add {0}", fileName(items[0].path)) else trn(items.size, "Add {0} files")
        // The files go to the vault that is in front now, when they are dropped: that home, captured once.
        // Until the last one is saved no other vault comes to the front (the auth thread's tasks, and what
        // they hand on, hold it: [pin]); a home that changed all the same takes nothing.
        val at = acting
        val quick = at.quick
        auth.execute {
            if (!verify(reason) || !stillActing(at)) return@execute
            io.execute {
                var saved = 0
                var failed = 0
                for (i in items) {
                    try {
                        val bytes = readDropped(i.path) ?: throw IllegalStateException("too large")
                        val name = fileName(i.path)
                        quick.saveLockedFile(name, mimeOf(name, i.path), bytes, i.folder)
                        saved++
                    } catch (e: Exception) { warn("locked drop", e); failed++ }
                }
                refreshUnsynced()
                onMain {
                    if (saved > 0 && vault == null) { stack.clear(); show(Screen.Home(note = dropNote(saved, skipped, locked = true))) }
                    if (failed > 0) { error = trn(failed, "{0} files were not added"); publish() }
                }
            }
        }
    }

    private fun deliverDrops(items: List<DroppedFiles.Item>, skipped: Int = 0) {
        if (items.size == 1 && items[0].folder.isEmpty()) { filePicked(items[0].path); return }
        val v = vault ?: return
        val folder = addFolder
        io.execute {
            var saved = 0
            var failed = 0
            items.forEach { i ->
                val name = fileName(i.path)
                try {
                    val bytes = readDropped(i.path) ?: throw IllegalStateException("too large")
                    v.addFile("", name, mimeOf(name, i.path), bytes, "", DroppedFiles.join(folder, i.folder))
                    saved++
                } catch (e: Exception) { warn("drop", e); failed++ }
            }
            onMain {
                if (vault !== v) return@onMain
                if (failed > 0) error = trn(failed, "{0} files were not added")
                else if (skipped > 0) error = dropNote(saved, skipped, locked = false)
                publish()
            }
        }
    }

    override fun saveFile(id: String?, label: String, notes: String) = onMain {
        val v = vault
        val p = picked
        if (v == null) { if (id == null && p != null && hasMain) saveLockedForm(p, label, notes); return@onMain }
        if (id == null && p == null) { formError(tr("Not saved")); return@onMain }
        val folder = addFolder
        io.execute {
            try {
                val saved = if (id != null) v.editFile(v.entry(id) ?: throw IllegalStateException("gone"), label, notes)
                else v.addFile(label, p!!.name, p.mime, p.bytes, notes, folder)
                // The list has it at once (onContents); its detail opens.
                onMain { if (vault === v) { stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id)) } }
            } catch (e: Exception) {
                warn("save file", e)
                formError(tr("Not saved"))
            }
        }
    }

    /**
     * Open: images, text and PDFs inside Vulti, from memory. Anything else, or
     * a PDF that can't be read (one with a password): "No preview. Use Export"
     * (the Mac uses Quick Look on a temporary decrypted copy; no decrypted copy
     * is written here).
     */
    override fun openFile(id: String) = onMain {
        val v = vault ?: return@onMain
        val e = v.entry(id) ?: return@onMain
        val f = e.file ?: return@onMain
        val kind = previewOf(f)
        // From its own detail, or from a card's or ID's photo (whose detail is the item's).
        val at = screen
        val noPreview = { if (at is Screen.Detail && at.id != id) { error = NO_PREVIEW; publish() } else show(Screen.Detail(id, NO_PREVIEW)) }
        if (kind == Preview.NONE) { noPreview(); return@onMain }
        io.execute {
            val p = try {
                v.readFile(e)?.let { bytes ->
                    when (kind) {
                        Preview.IMAGE -> FilePreview.Image(bytes)
                        Preview.PDF -> FilePreview.Pdf(PdfPages.open(bytes))
                        else -> FilePreview.Text(String(bytes, Charsets.UTF_8))
                    }
                }
            } catch (t: Exception) { null }
            onMain {
                when {
                    vault !== v || screen != at || at !is Screen.Detail -> (p as? FilePreview.Pdf)?.pages?.close() // locked or moved on meanwhile
                    p == null -> noPreview()
                    else -> { push(Screen.Preview(id)); preview = p; publish() }
                }
            }
        }
    }

    // A file someone shared with this account (APP-UI.md "Sharing", "A shared file"): its key
    // came in the package, so Open and Save… need no unlock. Its blob is read in place in the
    // owner's folder (an account here), or from member/blobs (a scanned share code).

    private fun sharedBlob(id: String): ByteArray? =
        if (membership?.owner != null) folderMember?.blob(id) else vaults.memberBlobs.read(id)

    override fun sharedFileHere(ref: uniffi.vulti_ffi.FileRef): Boolean = try {
        if (membership?.owner != null) folderMember?.hasBlob(ref.blob) == true else quick.hasSharedFile(ref)
    } catch (e: Exception) { false }

    override fun openSharedFile(ref: uniffi.vulti_ffi.FileRef) = onMain {
        if (vault != null) return@onMain
        val kind = previewOf(ref)
        val at = screen
        if (kind == Preview.NONE) { error = NO_PREVIEW; publish(); return@onMain }
        io.execute {
            val p = try {
                quick.openSharedFile(ref, ::sharedBlob)?.let { bytes ->
                    when (kind) {
                        Preview.IMAGE -> FilePreview.Image(bytes)
                        Preview.PDF -> FilePreview.Pdf(PdfPages.open(bytes))
                        else -> FilePreview.Text(String(bytes, Charsets.UTF_8))
                    }
                }
            } catch (t: Exception) { null }
            onMain {
                when {
                    vault != null || screen != at -> (p as? FilePreview.Pdf)?.pages?.close() // moved on meanwhile
                    p == null -> { error = NO_PREVIEW; publish() }
                    else -> { push(Screen.Preview(ref.blob, ref.label)); preview = p; publish() }
                }
            }
        }
    }

    override fun exportSharedFile(ref: uniffi.vulti_ffi.FileRef, target: Path) {
        io.execute {
            try {
                Files.write(target, quick.openSharedFile(ref, ::sharedBlob) ?: throw IllegalStateException("not here"))
            } catch (e: Exception) {
                warn("export", e)
                onMain { error = tr("Not exported"); publish() }
            }
        }
    }

    /** Export: the only way a file leaves the app, decrypted, to where the user chose. */
    override fun exportFile(id: String, target: Path) {
        val v = vault ?: return
        io.execute {
            val ok = try {
                val bytes = v.entry(id)?.let { v.readFile(it) } ?: throw IllegalStateException("not here")
                Files.write(target, bytes)
                true
            } catch (e: Exception) {
                warn("export", e)
                false
            }
            if (!ok) onMain { val s = screen; if (vault === v && s is Screen.Detail && s.id == id) show(Screen.Detail(id, tr("Not exported"))) }
        }
    }

    override fun usageOf(id: String): Pair<uniffi.vulti_ffi.EntryUsage, String?>? {
        val v = vault ?: return null
        val u = try { v.usage(id) } catch (e: Exception) { null } ?: return null
        return u to uniffi.vulti_ffi.usageLine(u, v.contents.devices)
    }

    /** Retire or Restore (SPEC.md 6.28). Retire goes back to the list, where the login no longer shows. */
    override fun setRetired(id: String, retired: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.entry(id)?.let { v.setRetired(it, retired) } } catch (e: Exception) { warn("retire", e) }
            onMain { if (vault === v && retired) home() else publish() }
        }
    }

    /** The detail's Label menu: saved at once as an edit of the login, nothing else changed. */
    override fun setLabel(id: String, label: String) {
        val v = vault ?: return
        io.execute {
            try { v.entry(id)?.takeIf { it.label != label }?.let { v.setLabel(it, label) } } catch (e: Exception) { warn("label", e) }
            onMain { if (vault === v) publish() }
        }
    }

    override fun delete(id: String) {
        val v = vault ?: return
        io.execute {
            try {
                v.entry(id)?.let { e ->
                    v.delete(e)
                    // A card's or ID's photos go with it.
                    e.item?.let { deletePhotos(v, uniffi.vulti_ffi.itemPhotos(it)) }
                }
            } catch (e: Exception) { warn("delete", e) }
            onMain { if (vault === v) home() }
        }
    }

    override fun resolve(p: PendingSave, r: SaveResolution) {
        val v = vault ?: return
        io.execute {
            try { v.resolve(p, r) } catch (e: Exception) { warn("resolve", e) }
            onMain { if (vault === v) { if (v.contents.pending.isEmpty()) home() else publish() } }
        }
    }

    // ------------------------------------------------------------- lock

    /** Lock. If the quick store missed changes, it is brought up to date first: with the key answers it already
     *  has (no check), or, when a new site needs the key, after one user check. */
    override fun lock() = onMain {
        if (vault == null) return@onMain
        if (!quick.isDirty) { lockNow(); return@onMain }
        val id = begin()
        auth.execute {
            try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
            if (!quick.isDirty) { onMain { if (id == flow) lockNow() }; return@execute }
            val ok = verify(tr("Update quick access"))
            if (ok) {
                openKeyWindow()
                try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
            }
            onMain { if (id == flow) lockNow() }
        }
    }

    private fun lockNow() {
        stopFlow()
        closeVault()
        home()
    }

    /**
     * Forget the vault: `bye` to the linked device, the key, the slots, and
     * everything shown from it. [revoke]: close the device key's window too
     * (not when the same user check still has to find the vault again).
     */
    private fun closeVault(revoke: Boolean = true) {
        // An ask waiting on the sheet is refused; the agent's grant pauses,
        // and the next unlock of this vault carries it on (SPEC.md 6.22).
        agentAnswer?.complete(null); agentAnswer = null; agentAsk = null
        // What is still open is asked again on the locked home, behind a user check ([nextLockedAsk]).
        loginAsk = null; loginSetAside.clear()
        // Automatic sessions end with `bye`; hosting stops; this computer browses as a locked device.
        if (vault != null) auto { it.setUnlocked(null) }
        autoLinks.forEach { it.bye() }
        autoLinks.clear()
        link?.bye()
        vault?.lock()
        quick.locked()
        dropKey()
        dropOpenKey()
        // Password health and the breach check's replies exist only while unlocked.
        health.clear()
        healthReport = null
        emergency?.let { k -> emergency = null; try { k.destroy() } catch (_: Exception) {} }
        openOne = false
        autoBackupTimer?.cancel(false); autoBackupTimer = null
        autoBackupAgain = false
        autoBackupFailed = false
        exportBusy = false
        exportNote = null
        csvSaved = null
        if (revoke) try { platform.deviceKey.revoke() } catch (_: Exception) {}
        vault = null
        link = null
        folderOwner = null
        shareAccounts = emptyList()
        pill = Pill.ALL
        filesMode = false
        fileFolder = ""
        emptyFolders = emptySet()
        saveToMain = false
        held = emptySet()
        preview = null
        picked = null
        importSheet = null
        codeImportSheet = null
        query = ""
        answerBrowser(false)
    }

    private fun checkIdle() {
        // An agent's grant holds the idle lock off until it ends (SPEC.md 6.22).
        agentGrant?.let { g ->
            if (config.clock() < g.until) return
            io.execute { agent.end() }
        }
        if (vault != null && config.clock() - lastActivity > AUTO_LOCK_MS) lockNow()
    }

    /**
     * The session locked (screen lock, sleep, user switch): lock the vault,
     * stop any flow (a code on screen carries the vault's name), and clear
     * Get's results.
     */
    private fun sessionLocked() {
        if (vault != null) { lockNow(); return }
        when (screen) {
            Screen.Loading -> {}
            is Screen.Home -> show(Screen.Home())
            else -> { stopFlow(); home() }
        }
    }

    /** Tests: as if the idle time had run out now. */
    internal fun idleCheckNow() = onMain { checkIdle() }
    /** Tests: until what the io thread has queued (a rebuild, a noted use) is done. */
    internal fun awaitIo() { io.submit {}.get(30, TimeUnit.SECONDS) }

    // ------------------------------------------------------------ list

    override fun setQuery(q: String) = onMain { query = q; publish() }
    override fun setSort(s: Sort) = onMain { sort = s; publish() }
    override fun setKind(k: Kind) = onMain { kind = k; publish() }
    override fun setPill(p: Pill) = onMain { pill = p; publish() }

    // ------------------------------------------------------------- folders
    // APP-UI.md "Files": the explorer's folders. Which files move is FileTree's.

    /** Where a file added now goes: the open folder on the Files side, the top from Passwords. */
    private val addFolder: String get() = if (filesMode) fileFolder else ""


    override fun setFilesMode(on: Boolean) = onMain { filesMode = on; publish() }

    override fun openFolder(path: String) = onMain { fileFolder = path; publish() }

    override fun newFolder(path: String) = onMain {
        if (path.isEmpty() || vault == null) return@onMain
        emptyFolders = emptyFolders + path
        publish()
    }

    override fun renameFolder(from: String, to: String) = onMain { if (from != to) moveFolder(from, to) }

    override fun deleteFolder(path: String) = onMain { moveFolder(path, FileTree.parent(path)) }

    /** Folder [from] becomes [to]: the empty ones are rewritten, and every file under it saved in one change. */
    private fun moveFolder(from: String, to: String) {
        val v = vault ?: return
        emptyFolders = emptyFolders.map { FileTree.moved(it, from, to) }.filter { it.isNotEmpty() }.toSet()
        val changed = FileTree.movedFiles(v.contents.entries, from, to)
        publish()
        if (changed.isEmpty()) return
        io.execute {
            try { v.moveFiles(changed) } catch (e: Exception) { warn("folder", e) }
            onMain { publish() }
        }
    }

    override fun moveFile(id: String, folder: String) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                val was = FileTree.folder(e) ?: return@execute
                if (was != folder) v.moveFiles(listOf(FileTree.placed(e, folder)))
            } catch (e: Exception) { warn("move file", e) }
            onMain { publish() }
        }
    }

    override fun setInDecoy(id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                if (e.file == null) v.setInDecoy(e, on)
            } catch (e: Exception) {
                warn("decoy", e)
            }
            onMain { publish() }
        }
    }

    // ------------------------------------------------- sharing: the owner
    // APP-UI.md "Sharing"; APP-PROTOCOL.md "Sharing". It works on the unlocked
    // vault, real or decoy, each with its own state; nothing here tells them apart.

    override fun setShared(id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                // While its kind is switched on it is shared anyway, and `ids` is left alone.
                val kind = uniffi.vulti_ffi.shareableKinds(v.contents.entries)[id] ?: return@execute
                if (!com.vulti.engine.Sharing.kindOn(v.contents.shared, kind)) v.setShared(e, on)
            } catch (e: Exception) {
                warn("share", e)
            }
            onMain { publish() }
        }
    }

    override fun setDecoyRetired(on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setDecoyRetired(on) } catch (e: Exception) { warn("decoy retired", e) }
            onMain { publish() }
        }
    }

    override fun setShareKind(kind: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setShareKind(kind, on) } catch (e: Exception) { warn("share kind", e) }
            onMain { publish() }
        }
    }

    override fun setShareEverything(on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setShareEverything(on) } catch (e: Exception) { warn("share everything", e) }
            onMain { publish() }
        }
    }

    override fun openSharing() = onMain { if (vault != null) push(Screen.SharingPane) }
    override fun openSharingKind(kind: String) = onMain { if (vault != null) push(Screen.SharingKind(kind)) }
    override fun openSharingMember(member: String) = onMain { if (vault != null) push(Screen.SharingMember(member)) }
    override fun openMemberKind(member: String, kind: String) = onMain { if (vault != null) push(Screen.SharingKind(kind, member)) }
    override fun openBotAlways(member: String) = onMain { if (vault != null) push(Screen.BotAlways(member)) }
    override fun openGrant(member: String, grant: String) = onMain { if (vault != null) push(Screen.GrantLogins(member, grant)) }

    override fun setAskFirst(member: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setAskFirst(member, on) } catch (e: Exception) { warn("ask first", e) }
            onMain { publish() }
        }
    }

    override fun setAlwaysAvailable(member: String, id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setAlwaysAvailable(member, id, on) } catch (e: Exception) { warn("always available", e) }
            onMain { publish() }
        }
    }

    /** End access: no confirmation; the grant ends now, here and on the vault's other devices. */
    override fun endLoginAccess(grant: String) {
        // The grant is the open vault's: ended in its home and no other.
        val its = vault?.home ?: return
        auto { it.endLoginAccess(grant, its) }
    }

    override fun setOwnChoice(member: String, same: Boolean) {
        val v = vault ?: return
        io.execute {
            try { v.setOwnChoice(member, !same) } catch (e: Exception) { warn("own choice", e) }
            onMain { publish() }
        }
    }

    override fun setMemberShareKind(member: String, kind: String?, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try { if (kind == null) v.setShareEverything(on, member) else v.setShareKind(kind, on, member) } catch (e: Exception) { warn("share kind", e) }
            onMain { publish() }
        }
    }

    override fun setMemberShared(member: String, id: String, on: Boolean) {
        val v = vault ?: return
        io.execute {
            try {
                val e = v.entry(id) ?: return@execute
                val kind = uniffi.vulti_ffi.shareableKinds(v.contents.entries)[id] ?: return@execute
                if (!com.vulti.engine.Sharing.kindOn(memberShare(v.sharedState(), member), kind)) v.setShared(e, on, member)
            } catch (e: Exception) {
                warn("share", e)
            }
            onMain { publish() }
        }
    }

    /** Remove: a phone gets "No longer shared" at its next scan; an account here at once, through its `.removed`. */
    override fun removeMember(id: String) {
        val v = vault ?: return
        val owner = folderOwner
        io.execute {
            try {
                val m = v.sharedState().members.firstOrNull { it.id == id } ?: return@execute
                v.removeMember(id)
                owner?.removed(v, m)
            } catch (e: Exception) {
                warn("remove member", e)
            }
            refreshAccounts(v)
        }
    }

    /** Share with an account here: a "mac" member with its card's name and key; its package follows at once (FolderOwner.keep). */
    override fun shareWithAccount(uid: Long) {
        val v = vault ?: return
        val f = folder ?: return
        io.execute {
            try {
                val card = f.cards().firstOrNull { it.uid == uid } ?: return@execute
                val state = v.sharedState()
                if (state.members.any { it.kind == "mac" && it.uid.toLong() == uid }) return@execute
                v.addMember(SharedMember(com.vulti.engine.newEntryId(), card.name, "mac", card.key, ByteArray(0),
                    uid.toUInt(), com.vulti.engine.nowSeconds().toULong()))
            } catch (e: Exception) {
                warn("share with account", e)
                onMain { error = tr("Not shared"); publish() }
            }
            refreshAccounts(v)
        }
    }

    /** Accounts with a valid card that are not members of [v]. Off the model thread. */
    private fun refreshAccounts(v: VaultSession) {
        val f = folder ?: return
        val rows = try {
            val members = v.sharedState().members.filter { it.kind == "mac" }.map { it.uid.toLong() }.toSet()
            f.cards().filter { it.uid !in members }.map { AccountRow(it.uid, it.name) }
        } catch (e: Exception) {
            emptyList()
        }
        onMain { if (vault === v) { shareAccounts = rows; publish() } }
    }

    /**
     * Show share code: the share QR. A new phone is asked about ("Share with
     * <name>?"); a member gets its update with no question. No user check:
     * the vault is unlocked and the package is sealed to the member's public key.
     */
    override fun showShareCode() = onMain {
        val v = vault ?: return@onMain
        val id = begin()
        push(Screen.Busy())
        sendProgress = null
        runEngine(id, null, shareHost = true) { e -> e.hostShare(v) }
    }

    /**
     * A click on the link status (APP-UI.md "Link status"): the open vault
     * shows its unlock code again; another device of the vault scans it,
     * opens, and links with this computer, which stays unlocked.
     */
    override fun showLinkCode() = onMain {
        val v = vault ?: return@onMain
        val id = begin()
        push(Screen.Busy())
        runEngine(id, null) { e -> e.hostLink(v) }
    }

    /** Share host: the other phone's last progress, for the picture at the end. */
    @Volatile private var sendProgress: com.vulti.engine.ShareProgress? = null

    private fun shareHostListener(id: Int) = object : EngineListener {
        override fun onQr(qr: String) = show(Screen.ShowCode(tr("Scan with their device"), qr, tr("Only the first time. After that it updates on its own while both have Vulti open"), copyable = true), id)
        override fun onShareAsk(name: String) = show(Screen.ShareAsk(name), id)
        // The other phone's progress, as the picture it shows, from this side.
        override fun onShareSending(progress: com.vulti.engine.ShareProgress) {
            sendProgress = progress
            show(Screen.Sharing(progress), id)
        }
    }

    override fun answerShare(share: Boolean) = onMain {
        if (screen !is Screen.ShareAsk) return@onMain
        val e = engine ?: return@onMain
        if (share) show(Screen.Busy())
        e.answerShare(share)
    }

    // ------------------------------------------------- sharing: a member

    /**
     * What the shared folder says now, at launch and when the app comes to
     * the front while locked: a `.removed` from the owner (leave, "No longer
     * shared" once), this account's card, a member's saves to its owner, and
     * the offers. Off the model thread.
     */
    private fun refreshSharing() {
        val of = acting
        val fm = folderMember
        var left = false
        if (fm != null) {
            left = try { fm.leaveIfRemoved() } catch (e: Exception) { warn("share", e); false }
            try { fm.publishCard(accountName, platform.deviceKey.publicKey) } catch (e: Exception) { warn("share card", e) }
            try { if (vaults.membership() != null) fm.deliver() } catch (e: Exception) { warn("share deliver", e) }
        }
        val m = try { vaults.membership() } catch (e: Exception) { null }
        val main = anyVault()
        val found = try { fm?.offers().orEmpty() } catch (e: Exception) { emptyList() }
        // A membership that came or went: browse for its owner or stop.
        auto { it.refresh() }
        val shared = vaults.hasShared
        val never = vault == null && vaults.unopened
        onMain {
            // (Read for a home that no longer acts, by a task that was under way: it says nothing of the one that does.)
            if (!stillActing(of)) return@onMain
            membership = m
            hasMain = main
            sharedContent = shared
            unopened = never
            offers = found.filter { it.id !in putOff }
            if (left && vault == null && screen is Screen.Home) show(Screen.Home(note = tr("No longer shared"))) else publish()
        }
    }

    /** Use: one user check, then the package is opened and accepted, and its file's owner is pinned. */
    override fun useOffer(offer: SharedFolder.Offer) = onMain {
        val fm = folderMember ?: return@onMain
        if (vault != null) return@onMain
        val id = begin()
        show(Screen.Busy())
        approve(tr("Use shared logins"), id) {
            val ok = try {
                fm.use(offer, platform.deviceKey.publicKey)
                true
            } catch (e: Exception) {
                warn("use share", e)
                false
            }
            if (ok) prefs.set(memberUpdatedKey(), System.currentTimeMillis())
            io.execute { refreshSharing() }
            onMain { if (id == flow) { stack.clear(); if (ok) show(Screen.Home()) else show(Screen.Result(false, tr("Not shared"))) } }
        }
    }

    override fun putOffOffer(offer: SharedFolder.Offer) = onMain {
        putOff += offer.id
        offers = offers.filter { it.id != offer.id }
        publish()
    }

    /** Leave (confirmed): the membership, the published vault, the quick store and the inbox go. */
    override fun leaveSharing() {
        io.execute {
            try { folderMember?.leave() ?: vaults.leave() } catch (e: Exception) { warn("leave", e) }
            prefs.set(memberUpdatedKey(), null)
            refreshSharing()
            onMain { stack.clear(); show(Screen.Home()) }
        }
    }

    /** The locked home offers Get with a vault of its own or one shared with it. */
    private fun anyVault(fallback: Boolean = false): Boolean = try {
        val own = vaults.hasVault()
        ownVault = own
        own || vaults.sharedVault() != null
    } catch (_: Exception) { fallback }

    /**
     * A scanned share code: the engine joins, and asks for the one approval
     * when the package arrives (onShareApproval). What is shared sits beside
     * any vault of its own.
     */
    private fun joinShare(qr: String, tailcat: String, id: Int) {
        show(Screen.Busy())
        runEngine(id, null) { e -> e.joinShare(qr, tailcat) }
    }

    /** Storage unread, Try again (and each time the window comes to the front): the move is run again; once whole, the start is finished. */
    override fun retryStorage() {
        if (!homes.stuck) return
        io.execute {
            if (!homes.retryStorage()) return@execute
            storageWhole()
        }
    }

    override fun setStorageAside() {
        if (!homes.stuck) return
        io.execute {
            if (!homes.canSetAside || !homes.setAside()) { onMain { publish() }; return@execute }
            storageWhole()
        }
    }

    /** Storage is whole again (io thread): the start is finished. */
    private fun storageWhole() {
        pin.free()
        run {
            homes.all.forEach { h -> try { h.vaults.ensureSlots() } catch (e: Exception) { warn("slots", e) } }
            try { homes.all.forEach { it.vaults.moveMembershipAside() } } catch (e: Exception) { warn("member", e) }
            val main = anyVault()
            val of = acting
            checkReminder()
            onMain { if (stillActing(of)) hasMain = main; publish() }
        }
    }

    override fun cameToFront() {
        retryStorage()
        val v = vault
        val owner = folderOwner
        if (v != null) io.execute { if (vault === v) { owner?.cameToFront(v); refreshAccounts(v) } }
        else io.execute { refreshSharing() }
        io.execute {
            val checkProblem = try { platform.userCheck.unavailableReason() } catch (e: Exception) { userCheckProblem }
            onMain { if (userCheckProblem != checkProblem) { userCheckProblem = checkProblem; publish() } }
        }
    }

    // ------------------------------------------------- generate password

    override fun generatePassword(): String = try { uniffi.vulti_ffi.generatePassword(genStyle.style) } catch (e: Exception) { "" }

    /** At once, so the Generate that follows uses it; kept in the settings for the next form. */
    override fun setGenStyle(style: GenStyle) {
        val st = style.copy(words = style.words.coerceIn(2, 5))
        genStyle = st
        io.execute {
            prefs.set("generator.words", st.words)
            prefs.set("generator.digits", st.digits)
            prefs.set("generator.special", st.special)
        }
        onMain { publish() }
    }

    // ------------------------------------------------- one-time-code setup links

    override fun receiveOtpauth(uri: String) = onMain {
        val t = try { parseOtpauth(uri) } catch (e: Exception) { null }
        if (t == null) { error = tr("That link isn't a one-time-code setup link."); publish(); return@onMain }
        receiveCode(t)
    }

    /** A setup code to put on a login: "Add code to" now, or after the next unlock (held in memory meanwhile). On the model thread. */
    private fun receiveCode(t: Totp) {
        if (vault != null) {
            stack.clear(); stack.addLast(Screen.VaultList); show(Screen.AddCode(t))
        } else {
            pendingCode = t
            if (screen is Screen.Home) show(Screen.Home(note = tr("Unlock to finish adding the code.")))
        }
    }

    override fun addCode(id: String, totp: Totp) = onMain {
        val old = vault?.entry(id) ?: return@onMain
        saveEntry(id, old.host, old.username, old.password, old.notes, old.quick, totp, old.loginUrl ?: "")
    }

    override fun newLoginWithCode(totp: Totp) = onMain {
        val name = totp.issuer.lowercase().filter { !it.isWhitespace() }
        val site = if (name.isEmpty() || name.contains('.')) name else "$name.com"
        stack.clear(); stack.addLast(Screen.VaultList)
        show(Screen.Edit(null, site, totp.account, "", totp))
    }

    // ------------------------------------------------------- password import

    override fun importPicked(file: Path) {
        val v = vault ?: return
        val existing = v.contents.entries
        io.execute {
            val sheet = try {
                if (Files.size(file) > PasswordImport.MAX_BYTES) throw ImportException.tooLarge
                ImportSheet(file.fileName.toString(), PasswordImport.plan(Files.readAllBytes(file), existing), file = file)
            } catch (e: ImportException) {
                onMain { error = e.message?.let(::say); publish() }
                return@execute
            } catch (e: Exception) {
                warn("import", e)
                onMain { error = tr("That file could not be read"); publish() }
                return@execute
            }
            onMain { if (vault === v) { importSheet = sheet; publish() } }
        }
    }

    /** Import: every new entry in one save, minus any that reached the vault since the sheet opened. */
    override fun confirmImport() = onMain {
        val v = vault ?: return@onMain
        val sheet = importSheet ?: return@onMain
        if (sheet.imported != null) return@onMain
        io.execute {
            try {
                val fresh = PasswordImport.notIn(v.contents.entries, sheet.plan.entries)
                v.addAll(fresh)
                onMain { if (importSheet === sheet) { importSheet = sheet.copy(imported = fresh.size); publish() } }
            } catch (e: Exception) {
                warn("import", e)
                onMain { error = tr("Not imported"); publish() }
            }
        }
    }

    /** The plain-text CSV to the Trash where the system has one, otherwise deleted. */
    override fun discardImportFile() = onMain {
        val sheet = importSheet ?: return@onMain
        val file = sheet.file ?: return@onMain
        io.execute {
            val gone = try {
                config.trash(file)
            } catch (e: Exception) {
                warn("discard", e)
                false
            }
            onMain {
                if (gone) { if (importSheet === sheet) importSheet = sheet.copy(discarded = true) } else error = tr("The CSV could not be removed")
                publish()
            }
        }
    }

    override fun closeImport() = onMain { importSheet = null; publish() }

    // --------------------------------------------- importing one-time codes

    override fun beginCodeImport() = onMain {
        if (vault == null) return@onMain
        codeImportSheet = CodeImportSheet(); publish()
    }

    override fun pickCodeExport(file: Path) {
        val v = vault ?: return
        io.execute {
            val sheet = try {
                if (Files.size(file) > PasswordImport.MAX_BYTES) throw ImportException.tooLarge
                CodeImportSheet(com.vulti.engine.CodeImport.fromFile(Files.readAllBytes(file)))
            } catch (e: Exception) {
                warn("code import", e)
                CodeImportSheet(error = ((e as? VultiException.Other)?.reason ?: e.message)?.let(::say) ?: tr("That file could not be read."))
            }
            onMain { if (vault === v) { codeImportSheet = sheet; publish() } }
        }
    }

    override fun addCodePicture(file: Path) {
        io.execute {
            val text = QrCodes.decode(file)
            onMain {
                val prev = codeImportSheet ?: CodeImportSheet()
                codeImportSheet = when {
                    text == null -> CodeImportSheet(prev.gathered, error = tr("No code in that picture."))
                    else -> com.vulti.engine.CodeImport.scan(prev.gathered, text)
                        ?.let { CodeImportSheet(it) }
                        ?: CodeImportSheet(prev.gathered, error = tr("That picture isn't a one-time code."))
                }
                publish()
            }
        }
    }

    override fun confirmCodeImport(choice: Map<Int, String>) = onMain {
        val v = vault ?: return@onMain
        val sheet = codeImportSheet ?: return@onMain
        if (sheet.imported != null) return@onMain
        io.execute {
            try {
                val actions = com.vulti.engine.CodeImport.resolve(v.contents.entries, sheet.gathered.codes, choice)
                if (actions.newLogins.isNotEmpty()) v.addAll(actions.newLogins)
                for ((old, code) in actions.attach) {
                    v.edit(old, old.host, old.username, old.password, old.notes, old.quick, code, old.loginUrl)
                }
                val n = actions.newLogins.size + actions.attach.size
                onMain { if (codeImportSheet === sheet) { codeImportSheet = CodeImportSheet(sheet.gathered, imported = n); publish() } }
            } catch (e: Exception) {
                warn("code import", e)
                onMain { error = tr("Not imported"); publish() }
            }
        }
    }

    override fun closeCodeImport() = onMain { codeImportSheet = null; publish() }

    // ------------------------------------------------------- backup and export
    // APP-UI.md "Settings", Backup and export; SPEC.md 6.17. On the vault that
    // is open, real or decoy, with the same screens. Nothing decrypted is
    // written but the CSV, behind its warning.

    override fun openBackup() = onMain { if (vault != null) push(Screen.Backup) }

    /** Save encrypted backup…: streamed into a file beside [target], then moved into its place. */
    override fun saveBackup(target: Path, withFiles: Boolean) = onMain {
        val v = vault ?: return@onMain
        if (exportBusy) return@onMain
        exportBusy = true
        exportNote = null
        publish()
        io.execute {
            val (note, failed) = try {
                val made = writeStreamed(target) { v.writeBackup(it, withFiles) }
                // Any saved backup: the reminder waits for the next change, and 7 days (SPEC.md 6.27, "Reminders").
                try { v.slot.setBackedUp(v.contents.entries, System.currentTimeMillis() / 1000) } catch (e: Exception) { warn("backup mark", e) }
                var line = tr("Backup saved as {0}.", target.fileName)
                if (made.missing > 0) line += " " + trn(made.missing, "{0} files are not on this device yet and not in the backup.")
                line to null
            } catch (e: Exception) {
                warn("backup", e)
                null to com.vulti.engine.BackupText.describe(e)
            }
            onMain {
                if (vault !== v) return@onMain
                exportBusy = false; exportNote = note; if (failed != null) error = failed
                // One-device setup's Back up your vault: saved, so on to Add a second device.
                if (failed == null && screen == Screen.KeepBackup) show(Screen.SecondDevice) else publish()
            }
        }
    }

    /** Restore from backup…: merged like a peer's changes, so nothing newer is undone. */
    override fun restoreBackup(file: Path) = onMain {
        val v = vault ?: return@onMain
        if (exportBusy) return@onMain
        exportBusy = true
        exportNote = null
        publish()
        io.execute {
            val (note, failed) = try {
                val r = Files.newInputStream(file).buffered().use { v.restoreBackup(it) }
                com.vulti.engine.BackupText.restored(r) to null
            } catch (e: Exception) {
                warn("restore", e)
                null to com.vulti.engine.BackupText.describe(e)
            }
            onMain { if (vault === v) { exportBusy = false; exportNote = note; if (failed != null) error = failed; publish() } }
        }
    }

    /** Export passwords as CSV… (after its warning): the logins in plain text, then "CSV saved". */
    override fun exportCsv(target: Path) = onMain {
        val v = vault ?: return@onMain
        exportNote = null
        io.execute {
            val ok = try { Fs.writeAtomic(target, v.loginsCsv()); true } catch (e: Exception) { warn("csv", e); false }
            onMain {
                if (vault !== v) return@onMain
                if (ok) csvSaved = target else error = tr("Not saved")
                publish()
            }
        }
    }

    /** "CSV saved": Move CSV to Trash (deleted where there is no trash), or Keep. */
    override fun doneWithCsv(delete: Boolean) = onMain {
        val file = csvSaved ?: return@onMain
        csvSaved = null
        if (!delete) { exportNote = tr("Delete {0} when you are done with it.", file.fileName); publish(); return@onMain }
        publish()
        io.execute {
            val gone = try { config.trash(file) } catch (e: Exception) { warn("discard", e); false }
            onMain {
                if (gone) exportNote = tr("The CSV is gone.") else error = tr("The CSV could not be removed")
                publish()
            }
        }
    }

    /** [body] writes into a new file beside [target], which then takes its place; a failure leaves nothing behind. */
    private fun <T> writeStreamed(target: Path, body: (java.io.OutputStream) -> T): T {
        val tmp = (target.toAbsolutePath().parent ?: target).resolve(".${Fs.randomName()}.tmp")
        try {
            val r = Files.newOutputStream(tmp).buffered().use { out -> body(out).also { out.flush() } }
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return r
        } finally {
            try { Files.deleteIfExists(tmp) } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------- export emergency key: host
    // APP-UI.md "Settings", Export emergency key; SPEC.md 6.18.

    override fun openExportKey() = onMain { if (vault != null) push(Screen.ExportKey) }

    /**
     * Export on [Screen.ExportKey]: a picture, or a QR under [passphrase]
     * (the same rules as Make key). The user check, then the vault locks (its
     * key share is about to change) and is found again under its name, and
     * the other devices scan this computer's codes in turn.
     */
    private fun exportKey(picture: Boolean, passphrase: String, again: String) {
        val session = vault ?: return
        val name = session.slot.name
        if (!picture) {
            val min = uniffi.vulti_ffi.minPassphraseLength().toInt()
            when {
                passphrase.length < min -> { formError(trn(min, "At least {0} characters")); return }
                passphrase != again -> { formError(tr("Not the same passphrase")); return }
                isVaultName(passphrase, name) -> { formError(tr("Use something other than the vault's name")); return }
            }
        }
        val id = begin()
        show(Screen.Busy())
        approve(tr("Export emergency key"), id) {
            onMainGet(Unit) { if (vault === session) closeVault(revoke = false); publish() }
            val at = vaults.locate(name)
            if (!at.hasVault) { at.close(); show(Screen.Result(false, tr("No vault on this device")), id); return@approve }
            runEngine(id, at) { e -> e.exportEmergencyKey(at, if (picture) null else passphrase) }
        }
    }

    // ------------------------------------------------- opening with the emergency key

    private fun dropOpenKey() {
        openKeyText = null
        openKeyPicture?.let { k -> openKeyPicture = null; try { k.destroy() } catch (_: Exception) {} }
    }

    /** Scan read a key (its QR, or a picture of it): "Emergency key", locked only. */
    private fun showOpenKey(text: String?, picture: uniffi.vulti_ffi.EmergencyKey?) {
        dropOpenKey()
        begin()
        stopCamera()
        stack.clear()
        show(Screen.OpenKey(passphrase = text != null))
        openKeyText = text
        openKeyPicture = picture
    }

    /**
     * Open on "Emergency key": a QR's passphrase is checked first, before
     * the user check ("Wrong passphrase"); then "Open <vault>?", and this
     * computer's share and the key's open the vault here alone, with no link.
     * As always, a name that is not the vault's opens the decoy vault.
     */
    override fun openWithKey(passphrase: String, vaultName: String) = onMain {
        if (vault != null || screen !is Screen.OpenKey) return@onMain
        val name = try { normalizeVaultName(vaultName) } catch (e: Exception) { formError(tr("Not a vault name")); return@onMain }
        val text = openKeyText
        val key = if (text != null) {
            try { com.vulti.engine.Emergency.open(text, passphrase) } catch (e: Exception) {
                stack.clear(); show(Screen.Result(false, tr("Wrong passphrase"))); return@onMain
            }
        } else openKeyPicture?.also { openKeyPicture = null } ?: return@onMain
        val id = begin()
        show(Screen.Busy())
        approve(tr("Open {0}?", name), id, onNo = { key.destroy() }) {
            var kept = false
            val (opened, line) = try {
                val at = vaults.locate(name)
                if (!at.hasVault) {
                    at.close()
                    // No vault for this name here: a one-device vault comes back from a backup and the other key.
                    kept = true
                    onMain { if (id == flow) offerRestore(name, key) else key.destroy() }
                    null to null
                }
                else try {
                    com.vulti.engine.Emergency.recover(vaults, at, key) to null
                } catch (e: com.vulti.engine.StaleKeyException) {
                    at.close(); null to STALE_KEY
                } catch (e: Throwable) { at.close(); throw e }
            } finally { if (!kept) key.destroy() }
            if (kept) return@approve
            if (opened != null) io.execute { checkReminder() }
            onMain {
                hasMain = anyVault(hasMain)
                if (opened == null) { if (id == flow) { stack.clear(); show(Screen.Result(false, line ?: tr("Failed"))) }; return@onMain }
                if (id != flow) { opened.emergency.destroy(); opened.vault.lock(); publish(); return@onMain }
                // Held before the list first shows, so no state says unlocked without it.
                emergency = opened.emergency
                enterUnlocked(opened.vault, null, id)
                if (vault !== opened.vault) { emergency = null; opened.emergency.destroy() }
                publish()
            }
        }
    }

    // ------------------------------------------------------------ rename: host

    /**
     * Rename vault: one user check derives the new name's slot, then every
     * other device of the vault scans in turn (one in a two-device vault),
     * and all of them move the vault together. This
     * computer locks when it is done; on failure it is back on the list with
     * the reason, unless the move had already started (then locked).
     */
    override fun renameVault(typed: String, again: String) = onMain {
        val session = vault ?: return@onMain
        val newName = try { normalizeVaultName(typed) } catch (e: Exception) { formError(tr("Not a vault name")); return@onMain }
        val same = try { normalizeVaultName(again) == newName } catch (e: Exception) { false }
        if (!same) { formError(tr("Names don't match")); return@onMain }
        val id = begin()
        show(Screen.Busy())
        if (openOne) {
            // One device: no QR, no other device; the vault moves to the new name's slot here.
            val name = session.slot.name
            approve(tr("Rename vault"), id) {
                onMainGet(Unit) { if (vault === session) closeVault(revoke = false); publish() }
                val at = vaults.locate(name)
                if (!at.hasVault) { at.close(); show(Screen.Result(false, tr("No vault on this device")), id); return@approve }
                runEngine(id, at) { e -> e.renameAlone(at, newName) }
            }
            return@onMain
        }
        approve(tr("Rename vault"), id) {
            val newSlot = vaults.slot(newName)
            worker.execute {
                if (id != flow || vault !== session) { newSlot.close(); return@execute }
                val host = newGuestHost()
                val oldSlot = session.slot
                val move = moves(session, newSlot)
                val listener = object : RenameListener {
                    override fun onRenameQr(phone: Int, of: Int, qr: String) {
                        askScan("rename")
                        show(Screen.ShowCode(if (phone == 1) tr("Scan with another device") else tr("Now scan with the third device"), qr), id)
                    }
                    override fun onCommitting() = show(Screen.Busy(tr("Renaming vault")), id)
                    override fun onJoin(progress: com.vulti.engine.JoinProgress) = showJoin(progress, id)
                }
                qrRunning(true)
                val decoySlot = session.decoySlot
                // The vault opened again under its new name with another device's partial (APP-PROTOCOL.md
                // "Ending unlocked"), holding the slots it opened with; null: left locked.
                var reopened: VaultSession? = null
                val failure = try {
                    val partials = RenameHost(host, platform.deviceName, listener).run(session, newSlot, newName) {
                        // Locked first, so nothing is saved into the old slot after the copy. Its slots stay
                        // open, to open the vault again with at the end.
                        val st = (oldSlot.state ?: throw com.vulti.engine.ProtocolException("no vault")).withRecent(oldSlot.recent())
                        link?.bye()
                        session.lock(closeSlots = false)
                        if (move) newSlot.save(st)
                    }
                    if (move) vaults.retire(oldSlot)
                    for (p in partials) {
                        reopened = p?.let { vaults.openRenamed(oldSlot, decoySlot, newSlot, newName, it) }
                        if (reopened != null) break
                    }
                    null
                } catch (e: Throwable) {
                    warn("rename", e)
                    e
                } finally {
                    if (reopened?.slot !== newSlot) newSlot.close()
                    // Locked here and not opened again: its slots close, as a lock would have.
                    if (reopened == null && session.isLocked) { oldSlot.close(); decoySlot?.close() }
                    cancelRun = null
                    qrRunning(false)
                }
                onMain {
                    val stillOpen = vault === session && !session.isLocked
                    val opened = reopened
                    if (failure == null && opened != null) {
                        if (vault === session) closeVault(revoke = false)
                        if (id != flow) { opened.lock(); publish(); return@onMain }
                        enterUnlocked(opened, null, id)
                        publish()
                        return@onMain
                    }
                    if (failure == null || !stillOpen) {
                        if (vault === session) closeVault()
                        if (id != flow) { publish(); return@onMain }
                        stack.clear()
                        if (failure == null) show(Screen.Result(true, tr("Renamed"), tr("Unlock with {0} from now on", newName)))
                        else show(Screen.Result(false, failureLine(reasonOf(failure))))
                        return@onMain
                    }
                    if (id != flow) return@onMain
                    // Back to the vault list with a line saying why.
                    stack.clear()
                    show(Screen.VaultList)
                    if (failure !is CancelledException) { error = failureLine(reasonOf(failure)); publish() }
                }
            }
        }
    }

    // ------------------------------------------------------ add device: host

    /**
     * Settings, Add device: a new device takes the place of a lost one. The
     * other device that has the vault scans the first code, the new device
     * the second. As on Android, the vault locks as the codes show (its key
     * share is about to change) and is found again under its name, under the
     * same user check.
     */
    override fun addDevice() = onMain {
        val session = vault ?: return@onMain
        val name = session.slot.name
        val two = devicesOf(session).size == 2
        val one = openOne
        val id = begin()
        show(Screen.Busy())
        approve(tr("Add a device"), id) {
            // Opened with the emergency key: the key's share is the second participant ("Add device with the emergency key").
            val key = onMainGet<uniffi.vulti_ffi.KeyShare?>(null) {
                val key = if (vault === session) emergency.also { emergency = null } else null
                if (vault === session) closeVault(revoke = false)
                publish()
                key
            }
            addingWithKey = key != null
            addingToTwo = two
            addingToOne = one
            val at = vaults.locate(name)
            if (!at.hasVault) { at.close(); key?.destroy(); show(Screen.Result(false, tr("No vault on this device")), id); return@approve }
            runEngine(id, at) { e -> try { if (key != null) e.addDeviceWithKey(at, key) else e.addDevice(at) } finally { key?.destroy() } }
        }
    }

    // ------------------------------------------------------------ delete vault

    /**
     * Delete vault (typed "DELETE"): this vault's slot on this computer, with
     * its decoy vault and, as the main vault, its quick store and inbox. Asked
     * for in the decoy vault, where the real vault's slot cannot be found
     * without its name, every vault file goes instead; either way the computer
     * then has no vault.
     */
    override fun deleteVault(confirm: String) = onMain {
        val v = vault ?: return@onMain
        if (confirm != "DELETE") { formError(tr("Type DELETE")); return@onMain }
        val slot = v.slot
        val decoySlot = v.decoySlot
        // Its home: the one in front (one vault is open at a time, in the home in front).
        val its = homes.front
        lockNow()
        show(Screen.Loading)
        io.execute {
            // From the vault or its decoy: the home's folder goes, with both slots, every file beside them
            // and its blobs. The other vault on this computer, if any, stays and comes to the front.
            try { homes.delete(its, slot, decoySlot) } catch (e: Exception) { warn("delete vault", e) }
            // (This task was the deleted vault's: what follows is about what is here now.)
            pin.free()
            // What was kept by the home's number goes with its vault; the other vault keeps its number and what is kept by it.
            prefs.set(memberUpdatedKey(its.number), null)
            folderMembers.clear()
            auto { it.refresh() }
            checkReminder()
            val main = anyVault()
            onMain { hasMain = main; refreshUnsynced(); home(); sayLeftover() }
        }
    }

    /** After a delete that left files: a deleted vault that may be back is never passed over in silence. */
    private fun sayLeftover() { if (homes.leftover) show(Screen.Home(note = tr("Vulti could not clear the old vault. Restart Vulti and try again."))) }

    // ------------------------------------------------------------ locked home

    /** Get: refused before the user check when too many lately; then one lookup. */
    override fun get(site: String, decoy: Boolean) = onMain {
        val host = getQuery(site) ?: run { show(Screen.Home(notFound = site.trim())); return@onMain }
        val wait = quick.waitSeconds()
        if (wait > 0) { show(Screen.Home(note = tooManyTries(wait))); return@onMain }
        val id = begin()
        val fm = folderMember
        approve(tr("Get {0}", host), id) {
            onMain { getting = true; publish() }
            val result = try {
                // A member account: a changed package first, under this Get's check; then the lookup, in the same window.
                if (fm != null && membership?.owner != null) try {
                    if (fm.refresh()) quick.approved()
                } catch (e: Exception) {
                    warn("share refresh", e)
                    quick.approved()
                }
                if (decoy) quick.findDecoy(host) else quick.find(host)
            } catch (e: GetThrottledException) {
                onMain { getting = false }
                show(Screen.Home(note = tooManyTries(e.seconds)), id); return@approve
            } catch (e: NotApprovedException) {
                null
            } catch (e: Exception) {
                warn("get", e)
                null
            }
            onMain { getting = false }
            show(when {
                result == null -> Screen.Result(false, tr("Not approved"))
                result.isEmpty() -> Screen.Home(notFound = host)
                else -> Screen.Home(found = Found(host, result))
            }, id)
            // Its piece of each code to the vault's devices that are here (SPEC.md 6.23).
            if (!result.isNullOrEmpty()) sendCodePieces(result, both = true)
        }
    }

    override fun openAddLocked(site: String) = onMain {
        if (vault != null) return@onMain
        stack.clear(); stack.addLast(Screen.Home())
        show(Screen.AddLocked(site = fullSite(site.trim())))
    }

    /** Edit on a Get result: the form starts as the login is; the site stays (another site would be another login). */
    override fun editLocked(login: FoundLogin) = onMain {
        if (vault != null || login.file != null) return@onMain
        stack.clear(); stack.addLast(Screen.Home())
        show(Screen.AddLocked(login.site, login.username, login.password, edit = true, totp = login.totp, notes = login.notes,
            shared = login.shared))
    }

    /**
     * Locked Add: into the main vault's inbox plus this computer's quick
     * store. One user check. A locked Edit names the login it changes by its
     * username before (`editOf`). On a member the save also goes to its owner:
     * at once into the shared folder (an account here), or at the next scan (a phone's way).
     */
    override fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?, loginPage: String) = onMain {
        val form = screen as? Screen.AddLocked
        val edit = form?.edit == true
        val host = (if (edit) form.site else null)?.let { siteToHost(it) } ?: siteToHost(site) ?: run { formError(tr("Not a site")); return@onMain }
        // A locked Add's login page; a locked Edit has none (its login keeps its own).
        val page = if (edit) null else loginPage.trim().takeIf { it.isNotEmpty() }?.let { try { normalizeLoginUrl(it, host) } catch (e: Exception) { null } }
        if (password.isEmpty()) { formError(tr("Password needed")); return@onMain }
        if (edit && username == form.username && password == form.password && notes == form.notes) { formError(tr("Nothing changed")); return@onMain }
        if (toShared != null) { saveToShared = toShared; io.execute { prefs.set("saveTo.shared", toShared) } }
        // An Edit goes where the login came from; Add where "Save to" says, or its own vault if it has one.
        val shared = if (edit) form.shared else (toShared ?: !ownVault)
        val id = begin()
        val fm = folderMember
        approve(tr("Save {0}", host), id) {
            try {
                quick.saveLocked(host, username, password, if (edit) form.totp else null, notes, if (edit) form.username else null,
                    toShared = shared, loginUrl = page, keepsPassword = edit && password == form.password,
                    // An Edit names what it changes: approving it sets only those (SPEC.md 6.20).
                    changes = if (!edit) emptyList() else listOfNotNull("password".takeIf { password != form.password },
                        "username".takeIf { username != form.username }, "notes".takeIf { notes != form.notes }).ifEmpty { listOf("password") })
                // Into the shared logins: their owner gets it.
                val m = try { if (shared) vaults.membership() else null } catch (e: Exception) { null }
                val note = when {
                    m != null && m.owner != null -> {
                        try { fm?.deliver() } catch (e: Exception) { warn("share deliver", e) }
                        tr("Saved. {0} gets it at their next unlock.", m.from)
                    }
                    m != null -> tr("Saved. Scan {0}'s code to send it.", m.from)
                    edit -> tr("Saved. Approve it at next unlock.")
                    else -> tr("Saved. Joins the vault at next unlock.")
                }
                io.execute { checkReminder() }
                onMain {
                    if (form?.fromBrowser == true) answerBrowser(true)
                    if (id == flow) { stack.clear(); show(Screen.Home(note = note)) }
                }
            } catch (e: Exception) {
                warn("locked save", e)
                onMain { if (id == flow) { show(form ?: Screen.Home()); formError = tr("Not saved"); publish() } }
            }
        }
    }

    override fun editSharedNote(note: FoundLogin) = onMain {
        if (vault != null || !note.shared || note.id.isEmpty() || note.item?.kind != "note") return@onMain
        stack.clear(); stack.addLast(Screen.Home())
        show(Screen.EditSharedNote(note.id, note.site, note.notes))
    }

    override fun saveSharedNote(title: String, text: String) = onMain {
        val form = screen as? Screen.EditSharedNote ?: return@onMain
        val changes = listOfNotNull("title".takeIf { title.trim() != form.title.trim() }, "notes".takeIf { text != form.text })
        if (changes.isEmpty()) { formError(tr("Nothing changed")); return@onMain }
        if (title.isBlank() && text.isBlank()) { formError(tr("Nothing to save")); return@onMain }
        val id = begin()
        val fm = folderMember
        approve(if (title.isBlank()) tr("Save note") else tr("Save {0}", title.trim()), id) {
            try {
                quick.saveLockedNoteEdit(form.id, title, text, changes)
                val m = try { vaults.membership() } catch (e: Exception) { null }
                val note = when {
                    m != null && m.owner != null -> {
                        try { fm?.deliver() } catch (e: Exception) { warn("share deliver", e) }
                        tr("Saved. {0} gets it at their next unlock.", m.from)
                    }
                    m != null -> tr("Saved. Scan {0}'s code to send it.", m.from)
                    else -> tr("Saved.")
                }
                onMain { if (id == flow) { stack.clear(); show(Screen.Home(note = note)) } }
            } catch (e: Exception) {
                warn("shared note", e)
                onMain { if (id == flow) { show(form); formError = tr("Not saved"); publish() } }
            }
        }
    }

    /** The locked home's "+", an item kind: its form, locked. Own vault only (the shared logins hold logins). */
    override fun openAddItemLocked(kind: String, preset: Map<String, String>) = onMain {
        if (vault != null || !hasMain || !ownVault || com.vulti.engine.Items.kind(kind) == null) return@onMain
        stack.clear(); stack.addLast(Screen.Home())
        show(Screen.AddItemLocked(kind, preset))
    }

    /**
     * Locked Add of an item: one user check, then into the main vault's inbox
     * (a new entry at the next unlock or automatic sync). The quick store is
     * not touched. A card's or ID's [photos] join the vault with it.
     */
    override fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, photos: List<ByteArray>) = onMain {
        val form = screen as? Screen.AddItemLocked ?: return@onMain
        if (!com.vulti.engine.Items.canSave(title, fields, notes)) { formError(tr("Nothing to save")); return@onMain }
        val name = title.trim().ifEmpty { com.vulti.engine.Items.kind(kind)?.name?.let(::say) ?: tr("item") }
        val id = begin()
        approve(tr("Save {0}", name), id) {
            try {
                quick.saveLockedItem(kind, title, fields, notes, photos)
                io.execute { checkReminder() }
                refreshUnsynced()
                onMain { if (id == flow) { stack.clear(); show(Screen.Home(note = tr("Saved. Joins the vault at next unlock."))) } }
            } catch (e: Exception) {
                warn("locked item", e)
                onMain { if (id == flow) { show(form); formError = tr("Not saved"); publish() } }
            }
        }
    }

    // ------------------------------------------------------------ browser

    private fun answerBrowser(saved: Boolean) {
        browserAnswer?.complete(saved)
        browserAnswer = null
    }

    /** The extension's requests, from the bridge's threads. */
    internal val browserActions: BrowserActions get() = browserFront

    /** The mark of [h]'s vault, as the extension is told it: of its own vault, else of the shared one, else of the one open in it. */
    private fun browserMark(h: com.vulti.engine.Home): String? = try {
        (h.vaults.homeVault() ?: h.vaults.sharedVault() ?: vault?.takeIf { h === homes.front }?.vaultBytes)?.let { com.vulti.engine.vaultMark(it) }
    } catch (e: Exception) { null }

    /**
     * The extension's answers: of the vault in front, and of no other
     * (docs/APP-PROTOCOL.md "Homes"). [fixed]: the vault that was in front
     * when the request arrived; the whole request is its, and once another
     * vault is in front it answers "gone" (a `save` alone still goes to it).
     */
    private inner class BrowserAnswers(private val fixed: com.vulti.engine.Home?) : BrowserActions {
        private val its: com.vulti.engine.Home get() = fixed ?: homes.front
        private val quick: QuickTier get() = its.quick
        private val vault: VaultSession? get() = this@DesktopModel.vault.takeIf { its === homes.front }
        /** Its own home's, read from it: the model's is of the home that acts (during (+), the new empty one). */
        private val hasMain: Boolean get() = try { its.vaults.hasVault() || its.vaults.sharedVault() != null } catch (_: Exception) { false }
        private fun openKeyWindow() { platform.deviceKey.authorize(config.keyWindowMs); quick.approved() }
        private fun sync(): com.vulti.engine.HomeSync? = autoSync.all.firstOrNull { it.of === its.vaults }
        /** Still the vault in front: what the user check took time for is answered only then. */
        private fun inFront(): Boolean = homes.front === its
        private val gone = BrowserFailure("gone")

        override fun fixed(): BrowserActions? = BrowserAnswers(homes.front)
        override fun mark(): String? = browserMark(its)
        override fun homes(): List<BrowserHome>? = if (!twoHomes) null else homes.frontFirst.mapNotNull { h ->
            browserMark(h)?.let { BrowserHome(h.number, homes.colour(h.number), it, h === homes.front) }
        }
        override fun front(mark: String): String? = frontFromBrowser(mark)

        override fun agentFill(host: String): AgentFill? = agent.fill(host)
        override fun agentFilled(rotation: String, report: AgentFillReport) = agent.filled(rotation, report)

        override fun used(host: String, username: String, on: String?): Boolean {
            if (!hasMain || !inFront()) return false
            // Got on one of its alternate sites: Recent is kept under the site it is saved for.
            val site = homeOf(its, host, username)
            val q = quick
            io.execute { try { q.used(site, username) } catch (e: Exception) {} }
            if (on == null) return false
            // Filled on a site it is not saved for (SPEC.md 6.32): now when the vault is open here, else at the next unlock.
            return try { vault?.let { it.addAltSite(site, username, on) > 0 } ?: quick.usedOn(site, username, on) }
            catch (e: Exception) { warn("alternate site", e); false }
        }

        /** The forms' Generate, with their kept options. */
        /** The forms' Generate; the popup's options change the kept ones, its longest length is for this password only. */
        override fun generate(style: BrowserGenStyle?): BrowserGenerated? {
            if (style != null && (style.words != null || style.digits != null || style.special != null)) {
                setGenStyle(GenStyle(style.words ?: genStyle.words, style.digits ?: genStyle.digits, style.special ?: genStyle.special))
            }
            val st = genStyle
            val p = try { AgentPasswordStyle.fitted(st.style, style?.max) } catch (e: Exception) { return null }
            return BrowserGenerated(p, st.words, st.digits, st.special)
        }

        /** Fill a card (SPEC.md 6.24): unlocked only, the open vault's cards after one user check ("Fill a card on host"). */
        override fun locked(): Boolean = this@DesktopModel.vault == null

        override fun cards(host: String): Result<List<BrowserCard>> {
            val v = vault ?: return Result.failure(BrowserFailure("locked"))
            val cards = BrowserCard.of(v.contents.entries)
            if (cards.isEmpty()) return Result.success(emptyList())
            val site = siteToHost(host) ?: host
            val answer = CompletableFuture<Result<List<BrowserCard>>>()
            auth.execute {
                answer.complete(try {
                    if (!verify(tr("Fill a card on {0}", site))) Result.failure(BrowserFailure(tr("Cancelled")))
                    else if (!inFront()) Result.failure(gone)
                    else { openKeyWindow(); Result.success(cards) }
                } catch (e: Exception) {
                    warn("browser cards", e)
                    Result.failure(BrowserFailure(tr("Cancelled")))
                })
            }
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }

        /**
         * Edit from the browser extension: the login on [host] named [before]
         * gets [username] and [password], its notes and code kept. No form:
         * one user check ("Save host"). Unlocked, the vault's login changes.
         * Locked, a locked Edit, approved at the next unlock. True: saved while locked.
         * [newSite]: the login's new site, when the form changed it (unlocked only: a locked Edit keeps the site).
         */
        override fun edit(host: String, before: String, username: String, password: String, newSite: String?): Result<Boolean> {
            if (!hasMain) return Result.failure(BrowserFailure(tr("No vault")))
            // Got on one of its alternate sites: the login is edited under the site it is saved for.
            val site = siteToHost(homeOf(its, host, before)) ?: return Result.failure(BrowserFailure(tr("Not a site")))
            val moved = newSite?.let { siteToHost(it) ?: return Result.failure(BrowserFailure(tr("Not a site"))) }?.takeIf { it != site }
            if (moved != null && vault == null) return Result.failure(BrowserFailure(tr("Unlock Vulti to change a login's site.")))
            val wait = quick.waitSeconds()
            if (wait > 0) return Result.failure(BrowserFailure(tooManyTries(wait)))
            val answer = CompletableFuture<Result<Boolean>>()
            auth.execute {
                answer.complete(try {
                    if (keyProblem != null) Result.failure(BrowserFailure(keyProblem!!))
                    else if (!verify(tr("Save {0}", site))) Result.failure(BrowserFailure(tr("Cancelled")))
                    else if (!inFront()) Result.failure(gone)
                    else {
                        openKeyWindow()
                        val v = vault
                        if (v != null) {
                            val old = v.contents.entries.firstOrNull {
                                !it.deleted && it.file == null && it.item == null && it.username == before && siteToHost(it.host) == site
                            }
                            if (old == null) Result.failure(BrowserFailure(tr("This login is no longer in the vault.")))
                            else {
                                v.edit(old, moved ?: old.host, username, password, old.notes, old.quick, old.totp, old.loginUrl)
                                Result.success(false)
                            }
                        } else if (moved != null) {
                            // Locked between the request and the check.
                            Result.failure(BrowserFailure(tr("Unlock Vulti to change a login's site.")))
                        } else {
                            if (quick.isDirty) try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
                            val was = quick.lookup(site).firstOrNull { it.username == before }
                            if (was == null) Result.failure(BrowserFailure(tr("This login is no longer saved for this site.")))
                            else {
                                // The one "Save" check covers the whole Edit, the lookup and then the save
                                // (as the Mac's one grant does): the quick tier counts it again for the save.
                                quick.approved()
                                quick.saveLocked(site, username, password, was.totp, was.notes, before, toShared = false, loginUrl = null,
                                    keepsPassword = password == was.password,
                                    changes = listOfNotNull("password".takeIf { password != was.password },
                                        "username".takeIf { username != before }).ifEmpty { listOf("password") })
                                io.execute { checkReminder() }
                                Result.success(true)
                            }
                        }
                    }
                } catch (e: NotApprovedException) {
                    Result.failure(BrowserFailure(tr("Not approved")))
                } catch (e: Exception) {
                    warn("browser edit", e)
                    Result.failure(BrowserFailure(tr("Not saved")))
                })
            }
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }

        override fun codeAsk(host: String, username: String): Result<String> {
            val site = siteToHost(host) ?: return Result.failure(BrowserFailure(tr("Not a site")))
            if (!inFront()) return Result.failure(gone)
            val ok = synchronized(askable) { askable[Triple(its, site, username)]?.let { System.currentTimeMillis() - it < ASKABLE_MS } == true }
            if (!ok) return Result.failure(BrowserFailure(tr("Get the login first")))
            return (try { sync()?.askCode(site, username) } catch (e: Exception) { null })?.also { askHome[it] = its.number }?.let { Result.success(it) } ?: Result.failure(BrowserFailure(tr("Not shared with this computer")))
        }

        // A member's ask, or this computer's own: the code of a login whose code needs two devices (SPEC.md 6.23).
        override fun codeAskStatus(id: String): com.vulti.engine.MyAsk? =
            if (askHome[id] != its.number) null else myAsk(id) ?: try { autoSync.codeBack(id, its.number) } catch (e: Exception) { null }

        // An ask made for the vault that was in front then, asked about when another is: not answered.
        override fun codeAskGone(id: String): Boolean = askHome[id].let { it != null && it != its.number } || !inFront()

        override fun askHeldCode(host: String, username: String): String? {
            val site = siteToHost(host) ?: return null
            if (!inFront()) return null
            val login = synchronized(browserHomes) {
                val h = heldForBrowser?.takeIf { it.of === its && it.site == site && System.currentTimeMillis() - it.atMs < HELD_MS } ?: return null
                h.logins.firstOrNull { l -> l.username == username }
            } ?: return null
            val piece = login.totp?.takeIf { !login.shared && it.piece.toInt() != 0 } ?: return null
            // A card's CVV has no field to send it back to: it shows on the other device, as before.
            if (piece.fixed) { sendCodePieces(listOf(login), its); return null }
            return try { sync()?.askCodeBack(login.site, login.username, piece)?.also { askHome[it] = its.number } } catch (e: Exception) { warn("ask code", e); null }
        }

        /** Fill: the Get flow for exactly this host. One user check, one lookup; first the quick store's rebuild if it is behind. */
        override fun query(host: String): Result<List<Credential>> {
            if (!hasMain && vault == null) return Result.failure(BrowserFailure(tr("No vault")))
            val site = siteToHost(host) ?: return Result.failure(BrowserFailure(tr("Not a site")))
            val wait = quick.waitSeconds()
            if (wait > 0) return Result.failure(BrowserFailure(tooManyTries(wait)))
            val answer = CompletableFuture<Result<List<Credential>>>()
            auth.execute {
                answer.complete(try {
                    if (keyProblem != null) Result.failure(BrowserFailure(keyProblem!!))
                    else if (!verify(tr("Get {0}", site))) Result.failure(BrowserFailure(tr("Cancelled")))
                    // Another vault came to the front during the check: this one is no longer shown outside the app.
                    else if (!inFront()) Result.failure(gone)
                    else {
                        openKeyWindow()
                        if (quick.isDirty) try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
                        // Unlocked here: the vault's whole code fills, as Show code would show it;
                        // locked, its piece of each code goes to the vault's devices that are here (SPEC.md 6.23).
                        val looked = quick.lookup(site)
                        noteHomes(its, site, looked)
                        val found = vault?.let { wholeCodes(looked, site, it.contents.entries) } ?: looked
                        // Held until the extension fills one (`used`): its piece then goes with the ask to send the code back.
                        holdForBrowser(its, site, found.map { FoundLogin(it.home.ifEmpty { site }, it.username, "", it.totp) })
                        // A member's shared logins whose code the owner keeps: the popup may ask for it (SPEC.md 6.30).
                        val now = System.currentTimeMillis()
                        synchronized(askable) {
                            askable.values.removeIf { now - it >= ASKABLE_MS }
                            found.filter { it.totp?.let { t -> t.secret.isEmpty() && t.piece.toInt() == 0 } == true }
                                .forEach { askable[Triple(its, site, it.username)] = now }
                        }
                        Result.success(found)
                    }
                } catch (e: GetThrottledException) {
                    Result.failure(BrowserFailure(tooManyTries(e.seconds)))
                } catch (e: NotApprovedException) {
                    Result.failure(BrowserFailure(tr("Not approved")))
                } catch (e: Exception) {
                    warn("browser get", e)
                    Result.failure(BrowserFailure(tr("Failed")))
                })
            }
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }

        /**
         * The popup's search: the locked home's Get for [query] (a bare name or a site), one user
         * check ("Get <query>"), logins only. Shown in the popup with Copy, never filled.
         */
        override fun find(query: String): Result<List<FoundLogin>> {
            if (!hasMain && vault == null) return Result.failure(BrowserFailure(tr("No vault")))
            val q = getQuery(query) ?: return Result.failure(BrowserFailure(tr("Not a site")))
            val wait = quick.waitSeconds()
            if (wait > 0) return Result.failure(BrowserFailure(tooManyTries(wait)))
            val answer = CompletableFuture<Result<List<FoundLogin>>>()
            auth.execute {
                answer.complete(try {
                    if (keyProblem != null) Result.failure(BrowserFailure(keyProblem!!))
                    else if (!verify(tr("Get {0}", q))) Result.failure(BrowserFailure(tr("Cancelled")))
                    else if (!inFront()) Result.failure(gone)
                    else {
                        openKeyWindow()
                        if (quick.isDirty) try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
                        Result.success(quick.find(q).filter { it.file == null && it.card == null && it.item == null })
                    }
                } catch (e: GetThrottledException) {
                    Result.failure(BrowserFailure(tooManyTries(e.seconds)))
                } catch (e: NotApprovedException) {
                    Result.failure(BrowserFailure(tr("Not approved")))
                } catch (e: Exception) {
                    warn("browser find", e)
                    Result.failure(BrowserFailure(tr("Failed")))
                })
            }
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }

        /** Save: the Add flow prefilled, in front; the answer comes when the form is saved or closed. True: saved while locked. */
        /**
         * Add from the browser extension, and its offer to save a login typed
         * into a page. No form: the extension's own was the form. One user
         * check ("Save host"), as its Edit has. Unlocked, the login joins the
         * vault; locked, it is a locked Add. True: saved while locked.
         */
        override fun save(host: String, username: String, password: String): Result<Boolean> {
            if (!hasMain && vault == null) return Result.failure(BrowserFailure(tr("No vault")))
            val site = siteToHost(host)?.let { withoutWww(it) } ?: return Result.failure(BrowserFailure(tr("Not a site")))
            val wait = quick.waitSeconds()
            if (wait > 0) return Result.failure(BrowserFailure(tooManyTries(wait)))
            val answer = CompletableFuture<Result<Boolean>>()
            auth.execute {
                answer.complete(try {
                    if (keyProblem != null) Result.failure(BrowserFailure(keyProblem!!))
                    else if (!verify(tr("Save {0}", site))) Result.failure(BrowserFailure(tr("Cancelled")))
                    // The vault that was in front when the request came takes it, also when the other is in
                    // front by now (it is locked then: a locked save). Deleted meanwhile: nothing is saved.
                    else if (homes.home(its.number) !== its) Result.failure(gone)
                    else {
                        openKeyWindow()
                        val v = vault
                        if (v != null) {
                            // Save never uses the decoy vault alone: the login also waits for the main vault.
                            if (v.isDecoy) try { quick.saveForMain(site, username, password) } catch (e: Exception) {}
                            v.add(site, username, password, "", true, null, null, null, "")
                            Result.success(false)
                        } else {
                            // The one "Save" check covers the save: the quick tier counts it.
                            quick.approved()
                            quick.saveLocked(site, username, password, null, "", null, toShared = !its.vaults.hasVault(), loginUrl = null,
                                keepsPassword = false, changes = emptyList())
                            io.execute { checkReminder() }
                            Result.success(true)
                        }
                    }
                } catch (e: NotApprovedException) {
                    Result.failure(BrowserFailure(tr("Not approved")))
                } catch (e: Exception) {
                    warn("browser save", e)
                    Result.failure(BrowserFailure(tr("Not saved")))
                })
            }
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }

        /**
         * Save 2FA code: the code goes on the site's login named [username]
         * (or its only login) after one user check ("Save site"), like an
         * edit. Unlocked: Vulti comes forward on the login's page, code
         * showing, and sends this computer's piece to the vault's other
         * devices, which show "site · username · 2FA" (SPEC.md 6.23).
         * Locked: a locked Edit, approved at the next unlock.
         */
        override fun addCode(code: Totp, host: String, username: String): Result<AddedCode> {
            val check = true
            if (!hasMain && vault == null) return Result.failure(BrowserFailure(tr("No vault")))
            if (!inFront()) return Result.failure(gone)
            val site = siteToHost(homeOf(its, host, username)) ?: return Result.failure(BrowserFailure(tr("Not a site")))
            val wait = quick.waitSeconds()
            if (wait > 0) return Result.failure(BrowserFailure(tooManyTries(wait)))
            val none = BrowserFailure(tr("No login for {0} in Vulti. Add it first, then save its 2FA code.", site))
            // A password login, not a passkey (it often has the same username) or a retired one.
            fun logins(v: VaultSession) = v.contents.entries.filter {
                !it.deleted && it.file == null && it.item == null && it.passkey == null && it.retiredAt == 0uL &&
                    siteToHost(it.host) == site && (username.isEmpty() || it.username == username)
            }
            vault?.let { v ->
                val found = logins(v)
                if (found.isEmpty()) return Result.failure(none)
                // Asked only when the usernames differ: one username twice would be asked again and again.
                val names = found.map { it.username }.distinct()
                if (names.size > 1) return Result.success(AddedCode.Pick(names))
            }
            val answer = CompletableFuture<Result<AddedCode>>()
            val run = Runnable {
                answer.complete(try {
                    if (check && keyProblem != null) Result.failure(BrowserFailure(keyProblem!!))
                    else if (check && !verify(tr("Save {0}", site))) Result.failure(BrowserFailure(tr("Cancelled")))
                    else if (!inFront()) Result.failure(gone)
                    else {
                        openKeyWindow()
                        val v = vault
                        if (v != null) {
                            val old = logins(v).firstOrNull()
                            if (old == null) Result.failure(BrowserFailure(tr("This login is no longer in the vault.")))
                            else {
                                val saved = v.edit(old, old.host, old.username, old.password, old.notes, old.quick,
                                    code.copy(alone = old.totp?.alone == true), old.loginUrl)
                                sendCodePieces(v.codePieces(listOf(saved)).map { FoundLogin(site, it.username, "", it.totp) }, its)
                                onMain {
                                    stack.clear(); stack.addLast(Screen.VaultList); show(Screen.Detail(saved.id))
                                    raise++
                                    publish()
                                }
                                Result.success(AddedCode.Saved(old.username, false))
                            }
                        } else {
                            if (quick.isDirty) try { quick.rebuildIfApproved() } catch (e: Exception) { warn("quick rebuild", e) }
                            // A code goes on a password login, never a passkey (it has the same username).
                            val found = quick.lookup(site).filter { it.passkey == null && (username.isEmpty() || it.username == username) }
                            // Asked only when the usernames differ: one username twice would be asked again and again.
                            val names = found.map { it.username }.distinct()
                            when {
                                found.isEmpty() -> Result.failure(none)
                                names.size > 1 -> Result.success(AddedCode.Pick(names))
                                else -> {
                                    val was = found[0]
                                    // The one "Save" check covers the lookup and the save, as for Edit.
                                    quick.approved()
                                    quick.saveLocked(site, was.username, was.password, code.copy(alone = was.totp?.alone == true),
                                        was.notes, was.username, toShared = false, loginUrl = null, keepsPassword = true,
                                        // Only the code: approving it sets that and nothing else (SPEC.md 6.20).
                                        changes = listOf("totp"))
                                    io.execute { checkReminder() }
                                    Result.success(AddedCode.Saved(was.username, true))
                                }
                            }
                        }
                    }
                } catch (e: NotApprovedException) {
                    Result.failure(BrowserFailure(tr("Not approved")))
                } catch (e: Exception) {
                    warn("browser add code", e)
                    Result.failure(BrowserFailure(tr("Not saved")))
                })
            }
            auth.execute(run)
            return try { answer.get() } catch (e: Exception) { Result.failure(BrowserFailure(tr("Vulti is closing"))) }
        }
    }

    /**
     * The extension's `front`: the vault with [mark] comes to the front, as a
     * tap on its logo does. In this order: a mark no vault here has: "gone";
     * the vault in front already: done (null), even with a vault open or
     * something in progress; a vault open here: "open"; a flow, a user
     * check, a setup or the colour picker up: "busy".
     */
    private fun frontFromBrowser(mark: String): String? {
        val answer = CompletableFuture<String?>()
        onMain {
            answer.complete(try {
                val to = homes.all.firstOrNull { it !== homes.adding && browserMark(it) == mark }
                when {
                    to == null -> "gone"
                    // In front already: done, whatever is open or in progress here.
                    to === homes.front -> null
                    vault != null -> "open"
                    // A flow, a user check, a setup or the colour picker is up: finished first.
                    !atRest() -> "busy"
                    else -> { otherToFront(); if (homes.front === to) null else "open" }
                }
            } catch (e: Exception) { warn("browser front", e); "gone" })
        }
        return try { answer.get() } catch (e: Exception) { "gone" }
    }

    private val browserFront = BrowserAnswers(null)


    // ------------------------------------------------------------ everywhere

    override fun usedLogin(site: String, username: String) = io.execute { quick.used(site, username) }

    override fun copy(text: String, secret: Boolean) {
        try { platform.copyToClipboard(text, secret) } catch (e: Exception) { warn("copy", e); return }
        if (secret) timers.schedule({
            // Only what Vulti put there: something copied since stays.
            try { if (platform.clipboardText() == text) platform.clearClipboard() } catch (e: Exception) { warn("clipboard", e) }
        }, config.clipboardClearMs, TimeUnit.MILLISECONDS)
    }

    /** Join: one at a time; the line under the buttons says how it went. */
    override fun joinWifi(ssid: String, password: String) = onMain {
        val w = wifi ?: return@onMain
        if (ssid.isEmpty() || joining) return@onMain
        val at = screen
        joining = true; joinLine = tr("Joining {0}…", ssid); publish()
        io.execute {
            val why = try { w.join(com.vulti.desktop.platform.WifiNetwork(ssid, password, if (password.isEmpty()) "None" else "WPA")) } catch (e: Throwable) { e.message ?: tr("failed") }
            onMain { if (screen == at) { joining = false; joinLine = if (why == null) tr("Joined {0}", ssid) else tr("Couldn't join {0}: {1}", ssid, why); publish() } }
        }
    }

    /** No share sheet on Windows and Linux: the mail app, with the code as the message. */
    override fun sendCode(code: String) {
        try { (config.openUrl ?: platform::open)(sendCodeMail(code)) } catch (e: Exception) { warn("send code", e) }
    }

    override fun showHelp(h: Help) = onMain { help = h; publish() }
    override fun closeHelp() = onMain { help = null; publish() }
    override fun dismissError() = onMain { error = null; publish() }

    // ------------------------------------------------- codes need two devices

    /** A member's shared logins a browser Get returned whose code the owner keeps, by (site, username): when ([ASKABLE_MS]). */
    private val askable = HashMap<Triple<com.vulti.engine.Home, String, String>, Long>()

    /** The other device's piece behind the 2FA ask, and when it came (kept ten minutes, in memory only). */
    private class CodePiece(val host: String, val username: String, val theirs: Totp, val atMs: Long,
                            /** The piece's id when a code field waits on the device that sent it (Send code). */
                            val backId: String? = null,
                            /** The home whose vault the login is in. */
                            val home: Int = 0)
    private var codePiece: CodePiece? = null
    private var codeAsk: CodeAskState? = null

    /** After a Get: this computer's piece of each code found, to the vault's devices connected by automatic sync. */
    /** Each piece of a code swapped for the vault's whole code of the same login (site and username): this device has the vault open. */
    /**
     * The logins the last Get of each page found on one of their alternate sites (SPEC.md 6.32), by
     * page site and username: the site each is saved for, so what the extension then asks about that
     * login (used, Edit, Save 2FA code) is done under its own site. In memory only.
     */
    private val browserHomes = HashMap<Pair<com.vulti.engine.Home, String>, Map<String, String>>()

    /** [of]: the vault whose Get it was; what one vault's Get found is never used for the other's login of the same name. */
    private fun noteHomes(of: com.vulti.engine.Home, site: String, found: List<Credential>) {
        val m = found.filter { it.home.isNotEmpty() }.associate { it.username to it.home }
        synchronized(browserHomes) { if (m.isEmpty()) browserHomes.remove(of to site) else browserHomes[of to site] = m }
    }

    /** The site the login [of] got on [page] as [username] is saved for; [page] when it is the page's own. */
    private fun homeOf(of: com.vulti.engine.Home, page: String, username: String): String =
        synchronized(browserHomes) { browserHomes[of to (siteToHost(page) ?: page)]?.get(username) } ?: page

    /** A vault left this computer, or another came to the front: nothing a browser Get found is kept. */
    private fun forgetBrowser(of: List<com.vulti.engine.Home>? = null) {
        synchronized(browserHomes) {
            if (of == null) { browserHomes.clear(); heldForBrowser = null }
            else { browserHomes.keys.removeIf { k -> of.any { it === k.first } }; if (of.any { it === heldForBrowser?.of }) heldForBrowser = null }
        }
        synchronized(askable) { if (of == null) askable.clear() else askable.keys.removeIf { k -> of.any { it === k.first } } }
    }

    internal fun wholeCodes(found: List<Credential>, site: String, entries: List<Entry>): List<Credential> = found.map { c ->
        val t = c.totp
        if (t == null || t.piece.toInt() == 0 || t.fixed) return@map c
        val own = c.home.ifEmpty { site }
        val whole = entries.firstOrNull { !it.deleted && it.retiredAt == 0uL && it.username == c.username && it.totp != null && siteToHost(it.host) == own }?.totp
        if (whole == null || whole.piece.toInt() != 0 || whole.secret.isEmpty()) c else c.copy(totp = whole)
    }

    /** The logins the browser's last Get found, with this computer's pieces of their codes: one filled is asked back ([HELD_MS]). */
    private class HeldForBrowser(/** The vault whose Get found them. */ val of: com.vulti.engine.Home, val site: String, val logins: List<FoundLogin>, val atMs: Long)
    private var heldForBrowser: HeldForBrowser? = null

    private fun holdForBrowser(of: com.vulti.engine.Home, site: String, found: List<FoundLogin>) {
        val withCodes = found.filter { l -> !l.shared && (l.totp?.piece?.toInt() ?: 0) != 0 }.take(MAX_CODE_PIECES)
        synchronized(browserHomes) { heldForBrowser = if (withCodes.isEmpty()) null else HeldForBrowser(of, site, withCodes, System.currentTimeMillis()) }
    }

    /**
     * [of]: the vault the logins are of (the one in front when the Get began); its sync sends them, or none does.
     * [both]: shown there, each shows here too.
     */
    private fun sendCodePieces(found: List<FoundLogin>, of: com.vulti.engine.Home = homes.front, both: Boolean = false) {
        val withCodes = found.filter { !it.shared && (it.totp?.piece?.toInt() ?: 0) != 0 }.take(MAX_CODE_PIECES)
        if (withCodes.isNotEmpty()) auto { a ->
            val to = a.all.firstOrNull { it.of === of.vaults } ?: return@auto
            withCodes.forEach { to.sendCodePiece(it.site, it.username, it.totp!!, both) }
        }
    }

    override fun showCode() = showCode(share = false)

    /** Share, on a 2FA ask whose code field waits on the other device: it fills there and the ask closes. A code shown here goes with no second check. */
    override fun shareCode() = onMain {
        val p = codePiece ?: return@onMain
        val t = codeAsk?.code
        if (t != null) { if (sendBack(p, t)) dismissCode() } else showCode(share = true)
    }

    /** Show code; with [share], the code goes back to the device whose code field waits, and the ask closes. */
    private fun showCode(share: Boolean) = onMain {
        val p = codePiece
        if (p == null || System.currentTimeMillis() - p.atMs >= PIECE_MS) {
            codeAsk = codeAsk?.copy(failed = true); publish(); return@onMain
        }
        val v = vault
        // The piece's own vault answers, and no other: the open vault when it is that one's, else that one's
        // locked store. Its home gone from this computer: no code.
        val its = homes.home(p.home)
        if (its == null) { codeAsk = codeAsk?.copy(failed = true); publish(); return@onMain }
        if (v != null && its === homes.front) {
            // Unlocked: the vault's own code.
            val t = if (p.theirs.fixed) v.contents.entries.firstOrNull {
                val i = it.item
                !it.deleted && i != null && i.kind == "card" && i.fields["cardholder"].orEmpty().trim() == p.username &&
                    i.title.trim().ifEmpty { "Card" } == p.host
            }?.item?.fields?.get("cvv")?.let { uniffi.vulti_ffi.totpFixedValue(it) }
            else v.contents.entries.firstOrNull {
                !it.deleted && it.username == p.username && it.totp != null && siteToHost(it.host) == p.host
            }?.totp?.takeIf { it.piece.toInt() == 0 }
            if (share && sendBack(p, t)) { dismissCode(); return@onMain }
            val waits = showThere(p, t)
            codeAsk = codeAsk?.copy(code = t, failed = t == null, back = waits); publish()
            if (t != null) auto { it.codeShown(p.host, p.username, p.home) }
            return@onMain
        }
        approve(tr("Show the code for {0}", p.host), null) {
            if (its !== acting) its.quick.approved()
            val t = try { its.quick.codeWith(p.host, p.username, p.theirs) } catch (e: Exception) { warn("show code", e); null }
            val sent = share && sendBack(p, t)
            val waits = !sent && showThere(p, t)
            onMain {
                // The same piece may have come again during the check (a second Get there): the approval
                // still counts. Another login's, another vault's or a changed code's piece is not it.
                val now = codePiece
                if (now != null && now.home == p.home && now.host == p.host && now.username == p.username && now.theirs == p.theirs) {
                    // Another code field waits there by now: nothing was sent to that one, so its ask stays.
                    val same = now.backId == p.backId
                    if (!sent) { codeAsk = codeAsk?.copy(code = t, failed = t == null, back = if (same) waits else now.backId != null); publish() }
                    else if (same) dismissCode()
                }
                if (t != null) auto { it.codeShown(p.host, p.username, p.home) }
            }
        }
    }

    /**
     * Show code or Show CVV: it shows on the device that asked too (SPEC.md 6.23), in its Get or filled into
     * the code field waiting there. Before codeShown, which acknowledges the piece. True: a code field still waits.
     */
    private fun showThere(p: CodePiece, t: Totp?): Boolean {
        if (t != null) auto { it.showThere(t, p.theirs, home = p.home) }
        return p.backId != null && !sendBack(p, t)
    }

    override fun shownThere(piece: Totp): com.vulti.engine.ShownThere? = try { autoSync.shownThere(piece) } catch (e: Exception) { null }

    /** Share: the other device has a code field waiting, so the code made here goes back to it and fills there (SPEC.md 6.23). */
    private fun sendBack(p: CodePiece, t: Totp?): Boolean {
        val id = p.backId ?: return false
        if (t == null || t.fixed) return false
        return try { autoSync.giveCodeBack(id, t, home = p.home) } catch (e: Exception) { warn("send code", e); false }
    }

    /** Deny: the other device's waiting code field hears there is no code, and the ask is set aside here. */
    override fun denyCode() = onMain {
        val p = codePiece
        if (p?.backId != null) auto { it.denyCodeBack(p.backId, p.home) }
        dismissCode()
    }

    // ------------------------------------------------ a member's ask for a code (SPEC.md 6.30)

    /** Open asks from members, by id, and the one shown. In memory only; on the main thread. */
    private val asksHere = LinkedHashMap<Pair<Int, String>, com.vulti.engine.MemberAsk>()
    /** An ask is one home's: the same id may be held for both vaults here. */
    private fun askKey(ask: com.vulti.engine.MemberAsk) = ask.home to ask.id
    /** Asks this computer approved by sending its piece: another device sends the code. */
    private val askSent = HashSet<Pair<Int, String>>()
    private var memberAsk: MemberAskState? = null

    /** The oldest open ask not yet answered here, unless one is showing. */
    private fun nextAsk() {
        val now = System.currentTimeMillis()
        asksHere.values.removeIf { now - it.atMs >= com.vulti.engine.ASK_MS }
        if (memberAsk == null) asksHere.values.firstOrNull { askKey(it) !in askSent }?.let { a ->
            memberAsk = MemberAskState(a, second = autoSync.askPiece(a.id, a.home) != null)
            raise++ // An ask waits two minutes: the window comes to the front, as for a bot's ask for logins.
        }
        publish()
    }

    override fun sendAskCode() = onMain {
        val shown = memberAsk ?: return@onMain
        val ask = shown.ask
        val id = ask.id
        // Shared: the ask closes at once; otherwise it stays with why.
        fun done(status: String, answered: Boolean) = onMain {
            if (answered) asksHere.remove(askKey(ask))
            if (memberAsk?.ask?.let { askKey(it) } != askKey(ask)) return@onMain
            if (answered) { memberAsk = null; nextAsk() } else { memberAsk = MemberAskState(ask, shown.second, status); publish() }
        }
        approve(tr("Share the code for {0} with {1}", ask.host, ask.member), null) {
            // The ask's own vault answers and no other (the same login can be in both vaults here):
            // its open vault if that is the one open, else that home's locked store; neither: no code here.
            val from = homes.askFrom(ask, vault)
            if (from == null) { done(tr("No code here for this login."), false); return@approve }
            if (from.vault == null && from.home !== acting) from.home.quick.approved()
            when (val a = from.answer(autoSync, ask)) {
                is com.vulti.engine.Homes.AskAnswer.Given -> done("", true)
                is com.vulti.engine.Homes.AskAnswer.None -> done(tr("No code here for this login."), false)
                is com.vulti.engine.Homes.AskAnswer.Piece -> {
                    onMain { if (a.sent) askSent.add(askKey(ask)) }
                    done(if (a.sent) tr("Approve on your other device too.") else tr("No other device of yours is reachable. Open Vulti on one, then try again."), false)
                }
            }
        }
    }

    override fun declineAsk() = onMain {
        val ask = memberAsk?.ask ?: return@onMain
        asksHere.remove(askKey(ask))
        auto { it.declineAsk(ask.id, ask.home) }
        memberAsk = null
        nextAsk()
    }

    override fun dismissMemberAsk() = onMain { memberAsk = null; nextAsk() }

    // ------------------------------------------------ a bot's ask for logins (SPEC.md 6.33)

    /** The ask shown; asks closed here without an answer (another device may still answer them). On the main thread. */
    private var loginAsk: LoginAskState? = null
    private val loginSetAside = HashSet<String>()

    /** The oldest open ask not set aside, unless one is showing; none while locked. */
    private fun nextLoginAsk() {
        if (loginAsk == null && vault != null) {
            val open = try { autoSync.loginAsks() } catch (e: Exception) { emptyList() }
            loginSetAside.retainAll(open.map { it.id }.toSet())
            open.firstOrNull { it.id !in loginSetAside }?.let { loginAsk = LoginAskState(it); raise++ }
        }
        publish()
    }

    /** Allow: one user check, then the ticked logins go to the bot for [minutes]. Nothing ticked is Decline. */
    override fun allowLoginAsk(ids: Set<String>, minutes: Int) = onMain {
        val shown = loginAsk ?: return@onMain
        if (shown.allowing || (vault == null) != shown.locked) return@onMain
        val ask = shown.ask
        val chosen = ids.filter { id -> ask.logins.any { it.id == id } }
        if (chosen.isEmpty()) { declineLoginAsk(); return@onMain }
        if (shown.locked) { allowLocked(shown, chosen, minutes); return@onMain }
        loginAsk = shown.copy(allowing = true); publish()
        auth.execute {
            val ok = verify(com.vulti.engine.LoginAskWords.checkReason(ask, chosen))
            val grant = if (ok) try { autoSync.allowLogins(ask.id, chosen, minutes, ask.home) } catch (e: Exception) { warn("allow logins", e); null } else null
            onMain {
                if (loginAsk?.ask?.id != ask.id) return@onMain
                // Allowed, or no longer open, or locked meanwhile: it closes. The check said no: it stays, to answer again.
                loginAsk = if (grant == null && !ok) LoginAskState(ask) else null
                if (loginAsk == null) nextLoginAsk() else publish()
            }
        }
    }

    override fun declineLoginAsk() = onMain {
        val shown = loginAsk ?: return@onMain
        if (shown.allowing) return@onMain
        if (shown.locked) {
            auto { it.declineLockedAsk(shown.ask.id, shown.ask.home) }
            lockedSetAside.add(shown.ask.id)
            closeReviewed()
            return@onMain
        }
        auto { it.declineLoginAsk(shown.ask.id, shown.ask.home) }
        loginAsk = null
        nextLoginAsk()
    }

    override fun closeLoginAsk() = onMain {
        // Set aside while locked, it still shows once the vault is open.
        if (vault == null) {
            if (lockedAsk?.checking == true || loginAsk?.allowing == true) return@onMain
            (lockedAsk?.ask?.id ?: loginAsk?.ask?.id)?.let { lockedSetAside.add(it) }
            closeReviewed()
            return@onMain
        }
        loginAsk?.let { loginSetAside.add(it.ask.id) }
        loginAsk = null
        nextLoginAsk()
    }

    // ---- the same ask on a locked computer: Review, one user check, then Allow or Decline. All on the main thread.

    private var lockedAsk: LockedLoginAskState? = null
    private val lockedSetAside = HashSet<String>()

    /** What Review opened (passwords): only while its ask is on the screen. */
    private var reviewedBots: List<uniffi.vulti_ffi.LockedBot>? = null

    /** What Review opened goes; the next ask waiting, or the same one behind a new check. */
    private fun closeReviewed() {
        if (loginAsk?.locked == true) loginAsk = null
        reviewedBots = null
        lockedAsk = null
        nextLockedAsk()
    }

    /** The oldest ask waiting on this locked computer, of the vault in front, not set aside; one answered elsewhere, or over, goes. */
    private fun nextLockedAsk() {
        if (vault != null) {
            lockedAsk = null; reviewedBots = null
            if (loginAsk?.locked == true) loginAsk = null
            nextLoginAsk()
            return
        }
        val open = try { autoSync.lockedLoginAsks() } catch (e: Exception) { emptyList() }
        val ids = open.map { it.id }.toSet()
        lockedSetAside.retainAll(ids)
        val up = loginAsk?.takeIf { it.locked }
        if (up != null && !up.allowing && up.ask.id !in ids) { loginAsk = null; reviewedBots = null }
        if (lockedAsk?.let { it.ask.id !in ids } == true) lockedAsk = null
        if (loginAsk == null && lockedAsk == null)
            open.sortedBy { it.atMs }.firstOrNull { it.id !in lockedSetAside }?.let { lockedAsk = LockedLoginAskState(it); raise++ }
        publish()
    }

    /** Review: one user check opens who asks, and which of the logins it asks for are in quick access here. */
    override fun reviewLoginAsk() = onMain {
        val shown = lockedAsk ?: return@onMain
        if (shown.checking || vault != null) return@onMain
        val ask = shown.ask
        lockedAsk = shown.copy(checking = true); publish()
        fun still() = vault == null && lockedAsk?.ask?.id == ask.id
        fun back(needsUnlock: Boolean = false) = onMain { if (still()) { lockedAsk = LockedLoginAskState(ask, needsUnlock = needsUnlock); publish() } }
        approve(com.vulti.engine.LoginAskWords.reviewReason, null, onNo = { back() }) {
            val bots = try { quick.lockedBots() } catch (e: Exception) { warn("review ask", e); null }
            val list = bots?.let { ask.reviewed(it) }
            if (bots == null || list == null) { back(needsUnlock = bots != null); return@approve }
            onMain {
                if (!still()) return@onMain
                lockedAsk = null
                reviewedBots = bots.filter { it.id == ask.memberId }
                loginAsk = LoginAskState(list, locked = true, needUnlock = ask.needUnlock(bots))
                publish()
                try {
                    timers.schedule({ onMain { if (loginAsk?.let { it.ask === list && !it.allowing } == true) closeReviewed() } },
                        com.vulti.engine.LOCKED_REVIEW_MS, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {}
            }
        }
    }

    /** Allow on the locked computer: the check was Review's. */
    private fun allowLocked(shown: LoginAskState, chosen: List<String>, minutes: Int) {
        val bots = reviewedBots ?: run { closeReviewed(); return }
        loginAsk = shown.copy(allowing = true); publish()
        io.execute {
            try { autoSync.allowLockedLogins(shown.ask.id, bots, chosen, minutes, shown.ask.home) } catch (e: Exception) { warn("allow logins, locked", e) }
            onMain { if (loginAsk?.ask?.id == shown.ask.id) closeReviewed() }
        }
    }

    override fun askOwnerCode(host: String, username: String): String? {
        val at = homes.front
        return try { autoSync.all.firstOrNull { it.of === at.vaults }?.askCode(host, username)?.also { askHome[it] = at.number } } catch (e: Exception) { null }
    }

    /** This computer's own asks (a member's for the owner's code, a code asked back), by id: the home whose vault each is of. */
    private val askHome = java.util.concurrent.ConcurrentHashMap<String, Int>()

    override fun myAsk(id: String): com.vulti.engine.MyAsk? = try { askHome[id]?.let { autoSync.myAsk(id, it) } } catch (e: Exception) { null }

    override fun dismissCode() = onMain {
        // Done: this computer's acknowledgement; the device that sent the piece stops sending it.
        codeAsk?.let { c -> auto { it.codeShown(c.host, c.username, c.home) } }
        codeAsk = null; codePiece = null; publish()
    }

    companion object {
        /** At most this many files from one drop. */
        private const val MAX_DROP = 20
        /** How long another device's piece of a code is good for here (SPEC.md 6.23). */
        private const val PIECE_MS = 600_000L
        /** How long after a browser Get its member's logins may ask for a code. */
        private const val ASKABLE_MS = 600_000L
        /** Pieces sent per Get. */
        private const val MAX_CODE_PIECES = 3
        /** How long the pieces of a browser Get wait for the fill that asks one back. */
        private const val HELD_MS = 60_000L
        /** The extension's id, fixed by the `key` in extension/manifest.json (apple/Mac/BrowserService.swift). */
        const val EXTENSION_ID = "lpoabbcehnneneflmhfkmfahdhieedgm"
        /** The argument the Linux reminder timer starts the app with (Main.kt). */
        const val REMIND_ARG = "--remind"
        /** Prefs: when a member's shared logins last came, by a scan or automatic sync (ms): "Updated <time>". */
        private const val MEMBER_UPDATED = "member.updated"
        /** "Updated <time>" of a member's shared logins, kept per home. */
        internal fun memberUpdatedKey(home: Int) = if (home == 0) MEMBER_UPDATED else "$MEMBER_UPDATED.$home"
        /** Prefs: Settings, "Check for breached passwords" (off by default; this computer only). */
        private const val BREACH_CHECK = "health.breachCheck"
        /** How long Scan waits for the camera before showing its preview with a spinner. */
        internal const val CAMERA_WAIT_MS = 600L
        /** The size a gallery picture is made at to hide a key in (4:3). */
        const val GALLERY_WIDTH = 2048
        const val GALLERY_HEIGHT = 1536

        /**
         * The vulti-relay bundled with the app: the `vulti.relay` property
         * (development, tests), else the packaged app's resources folder
         * (compose.application.resources.dir). Null when there is none.
         */
        internal fun bundledRelay(): Path? {
            val exe = if (System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")) "vulti-relay.exe" else "vulti-relay"
            val candidates = listOfNotNull(
                System.getProperty("vulti.relay")?.let { Path.of(it) },
                System.getProperty("compose.application.resources.dir")?.let { Path.of(it, exe) },
            )
            return candidates.firstOrNull { Files.isRegularFile(it) }?.toAbsolutePath()
        }
    }
}
