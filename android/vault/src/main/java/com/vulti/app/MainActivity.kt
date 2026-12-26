// Hosts the Compose UI (ui/Screens.kt) and connects it to Controller: the
// controller's screen and data become a UiState, and the screens' requests go
// back to the controller. Also the camera, biometrics, Wi-Fi watching and the
// window flags that depend on the screen.
package com.vulti.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.vulti.engine.PhotoClean
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import uniffi.vulti_ffi.parseOtpauth
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.vulti.app.ui.Actions
import com.vulti.app.ui.UiState
import com.vulti.app.ui.VultiApp
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.FoundLogin
import java.util.concurrent.Executors

const val EXTRA_SAVE_TOKEN = "com.vulti.app.SAVE_TOKEN"
/** Files shared to Vulti, passed on by ShareActivity (FilesHandoff token; read permission in the clip). */
const val EXTRA_FILES_TOKEN = "com.vulti.app.FILES_TOKEN"

class MainActivity : FragmentActivity(), Ui {
    private lateinit var controller: Controller
    private var state by mutableStateOf(UiState(Screen.Home()))
    private var keyStorageLabel: String? = null
    private var scanner: QrScanner? = null
    private var preview: PreviewView? = null
    private val io = Executors.newSingleThreadExecutor()

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScanner() else controller.cancel()
    }

    // "+", File: the system picker, one file of any type.
    /** The daily reminder: whatever the answer, nothing else changes. */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun feel(f: Feel) {
        window.decorView.performHapticFeedback(when (f) {
            Feel.CONFIRM -> HapticFeedbackConstants.CONFIRM
            Feel.REJECT -> HapticFeedbackConstants.REJECT
            Feel.ATTENTION -> HapticFeedbackConstants.LONG_PRESS
            Feel.TAP -> HapticFeedbackConstants.CLOCK_TICK
        })
    }

    override fun askNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33) try { notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) {}
    }

    /** Nearby devices (Bluetooth), for the watch's nearby check: after the answer, whatever it is, the add goes on. */
    private var nearbyDone: (() -> Unit)? = null
    private val nearbyPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val done = nearbyDone; nearbyDone = null; done?.invoke()
    }

    override fun askNearby(done: () -> Unit) {
        val need = arrayOf(android.Manifest.permission.BLUETOOTH_ADVERTISE, android.Manifest.permission.BLUETOOTH_CONNECT)
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) return done()
        nearbyDone = done
        try { nearbyPermission.launch(need.toTypedArray()) } catch (_: Exception) { nearbyDone = null; done() }
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> controller.filePicked(uri) }
    /** Choose image: the system photo picker; the image is read into memory, no copy is kept. */
    private val pickVisual = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        io.execute {
            val bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (e: Exception) { null }
            runOnUiThread { controller.picturePicked(bytes) }
        }
    }

    // "+", Choose from Photos: the system photo picker, several images. It needs no
    // permission and gives only what the user picks.
    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(PhotoClean.PICK_LIMIT)) { uris ->
        controller.photosPicked(uris)
    }

    // Export: the system "save as" dialog with the file's own name and type.
    private var exportMime = "application/octet-stream"
    private val createDocument = registerForActivityResult(object : ActivityResultContracts.CreateDocument("application/octet-stream") {
        override fun createIntent(context: Context, input: String): Intent = super.createIntent(context, input).setType(exportMime)
    }) { uri -> controller.exported(uri) }

    // Automatic backup: the folder the backup is written to after every change.
    private val openTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> controller.folderPicked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        controller = Controller.get(this)
        controller.onWifi = ::onWifi
        state = snapshot()
        setContent {
            VultiApp(state, actions, scanTotp = { onResult -> TotpCameraHost(onResult) },
                takePhoto = { PhotoCamera(this@MainActivity, controller::photoTaken, controller::cameraDenied) }) { modifier ->
                AndroidView(
                    factory = { ctx ->
                        PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
                            .also { pv -> preview = pv; pv.post { startScanner() } }
                    },
                    modifier = modifier,
                    onRelease = { stopScanner(); preview = null },
                )
            }
        }
        // Vulti's own fields must not be offered to autofill (including Vulti's own service).
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (!controller.back()) finish() }
        })
        handleSaveIntent(intent)
        handleOtpauth(intent)
        handleCodeLink(intent)
        handleSharedFiles(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSaveIntent(intent)
        handleOtpauth(intent)
        handleCodeLink(intent)
        handleSharedFiles(intent)
    }

    /**
     * A Vulti code the Camera app opened Vulti with (a vulti.org/c link):
     * taken as if Vulti's own scanner had read it, once the screen is up.
     */
    private fun handleCodeLink(intent: Intent?) {
        val code = intent?.data?.toString()?.let { uniffi.vulti_ffi.codeFromLink(it) } ?: return
        intent.data = null
        window.decorView.post { controller.scanned(code) }
    }

    /** A site's otpauth:// setup link (Vulti picked to open them). */
    private fun handleOtpauth(intent: Intent?) {
        val uri = intent?.data?.takeIf { it.scheme.equals("otpauth", ignoreCase = true) } ?: return
        intent.data = null
        controller.receiveOtpauth(uri.toString())
    }

    private fun handleSharedFiles(intent: Intent?) {
        val token = intent?.getStringExtra(EXTRA_FILES_TOKEN) ?: return
        intent.removeExtra(EXTRA_FILES_TOKEN)
        controller.filesShared(FilesHandoff.take(token) ?: return)
    }

    private fun handleSaveIntent(intent: Intent?) {
        val r = SaveHandoff.take(intent?.getStringExtra(EXTRA_SAVE_TOKEN)) ?: return
        controller.openSave(r.site, r.username, r.password, r.loginPage)
    }

    private val wifiWatcher = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { networkChanged() }
        override fun onLost(network: Network) = runOnUiThread { networkChanged() }
    }
    /** Any network that reaches the internet (mobile data too): enough over tailcat. */
    private val internetWatcher = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { networkChanged() }
        override fun onLost(network: Network) = runOnUiThread { networkChanged() }
    }

    private fun connectivity() = getSystemService(ConnectivityManager::class.java)

    /**
     * Other devices are found on the local network (Wi-Fi), over Tailscale,
     * or from anywhere over tailcat once this phone has a tailcat address
     * (APP-PROTOCOL.md "Over tailcat"): then any network that reaches the
     * internet will do, mobile data included.
     */
    @Suppress("DEPRECATION")
    private fun onWifi(): Boolean {
        val cm = connectivity()
        val caps = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
        // Tailscale reaches the vault's other devices without Wi-Fi too.
        return caps.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } ||
            com.vulti.engine.Tailnet.addresses().isNotEmpty() ||
            (controller.hasTailcat() && caps.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })
    }

    /**
     * [onWifi] for a render: it lists every network and interface, so a render
     * reuses the answer for a moment. A network change clears it ([networkChanged]).
     */
    private var wifiAt = 0L
    private var wifiLast = false
    private fun onWifiNow(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (wifiAt == 0L || now - wifiAt > 2_000) { wifiLast = onWifi(); wifiAt = now }
        return wifiLast
    }
    private fun networkChanged() { wifiAt = 0L; render() }

    override fun onStart() {
        super.onStart()
        // Storage unread: tried again each time the app comes to the front.
        controller.retryStorage()
        wifiAt = 0L
        controller.ui = this
        controller.onChange = { render() }
        controller.refreshUnsynced()
        connectivity().registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifiWatcher)
        connectivity().registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), internetWatcher)
        render()
    }

    override fun onStop() {
        if (controller.ui === this) controller.ui = null
        controller.onChange = null
        connectivity().unregisterNetworkCallback(wifiWatcher)
        connectivity().unregisterNetworkCallback(internetWatcher)
        stopScanner()
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        controller.touch()
    }

    override fun authenticate(title: String, done: (Boolean) -> Unit) = Biometrics.prompt(this, title, done)

    override fun pickFile(): Boolean = try { openDocument.launch(arrayOf("*/*")); true } catch (e: ActivityNotFoundException) { false }

    override fun pickPhotos(): Boolean = try {
        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)); true
    } catch (e: ActivityNotFoundException) { false }

    override fun pickPicture(): Boolean = try {
        pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)); true
    } catch (e: ActivityNotFoundException) { false }

    override fun exportFile(name: String, mime: String): Boolean {
        exportMime = mime
        return try { createDocument.launch(name); true } catch (e: ActivityNotFoundException) { false }
    }

    override fun pickFolder(): Boolean = try { openTree.launch(null); true } catch (e: ActivityNotFoundException) { false }

    // ------------------------------------------------------------- state

    private fun snapshot(): UiState {
        val v = controller.vault
        val facts = controller.facts()
        return UiState(
            screen = controller.screen,
            entries = controller.entries(),
            pending = v?.contents?.pending ?: emptyList(),
            ready = v?.ready == true,
            linkedTo = controller.linkedTo(),
            syncedAtMs = controller.syncedAtMs(),
            fetching = controller.fetching(),
            onWifi = onWifiNow(),
            query = controller.query,
            sort = controller.sort,
            kind = controller.kind,
            filesMode = controller.filesMode,
            fileFolder = controller.fileFolder,
            fileFolders = if (v != null) controller.fileFolders() else emptySet(),
            held = controller.held,
            preview = controller.preview,
            hasMain = facts.hasMain,
            homes = com.vulti.app.ui.HomesUi(front = controller.frontHome, colour = controller.frontColour, other = controller.otherColour,
                otherInbox = controller.otherInbox, canAdd = facts.hasMain && controller.canAddVault, picking = controller.pickingColour,
                reduceMotion = reduceMotion(), unread = controller.storageUnread, canSetAside = controller.canSetStorageAside, inUse = controller.colourInUse,
                unopened = controller.unopenedHere()),
            unsynced = controller.unsyncedCount,
            news = controller.newsCount,
            // The Inbox is the front vault's: its connections only.
            connections = com.vulti.engine.Connections.now(controller.frontHome),
            connectionsWaiting = com.vulti.engine.Connections.waiting(controller.frontHome),
            inboxRefs = controller.inboxRefs(),
            quickBuilding = controller.quickBuilding,
            getting = controller.getting,
            vaultName = controller.vaultName,
            decoyIds = controller.decoyIds(),
            decoyRetired = controller.decoyRetired(),
            recent = controller.recentUsed(),
            usedBefore = controller.usedBefore(),
            decoyOnly = controller.decoyOnly,
            sharedIds = controller.sharedIds(),
            passkeys = controller.passkeyFolds(),
            sharedOnly = controller.sharedOnly,
            withMeOnly = controller.withMeOnly,
            sharedSites = controller.sharedSites,
            sharedSitesMissing = controller.sharedSitesMissing,
            join = controller.join,
            hasOwnVault = facts.hasOwn,
            noVault = v == null && facts.noVault,
            identityProblem = controller.identityProblem,
            identityLost = controller.identityLost,
            sharing = controller.sharing(),
            memberSharing = when (val s = controller.screen) {
                is Screen.SharingMember -> controller.memberSharing(s.member)
                is Screen.SharingKind -> s.member?.let { controller.memberSharing(it) }
                else -> null
            },
            members = controller.members(),
            loginGrants = controller.loginGrants(),
            botLogins = when (val s = controller.screen) {
                is Screen.SharingMember -> controller.botLogins(s.member)
                is Screen.BotAlways -> controller.botLogins(s.member)
                else -> emptyList()
            },
            memberDigests = controller.memberDigests(),
            sharedBy = controller.sharedBy(),
            sharedUpdatedMs = controller.sharedUpdatedMs(),
            remindUnsynced = controller.remindUnsynced,
            irohTrial = if (IrohTrial.built) IrohTrial.on(this) else null,
            irohLines = if (IrohTrial.built) IrohTrial.lines() else emptyList(),
            devices = controller.devices(),
            watches = if (controller.screen == Screen.SettingsPage) controller.watches() else emptyList(),
            canAddWatch = controller.screen == Screen.SettingsPage && controller.canAddWatch(),
            watchSetup = controller.canSetUpWatch(),
            settingUpWatch = controller.setupWatch,
            hasWatch = v == null && facts.mainOneDevice && controller.hasWatchHere(),
            lostDevices = controller.lostDevices(),
            activity = controller.activity(),
            keyStorage = keyStorageLabel,
            health = if (v != null) controller.healthReport else null,
            breachCheck = controller.breachCheck,
            breachIncomplete = v != null && controller.breachCheck && controller.breachIncomplete,
            backupFiles = if (controller.screen == Screen.BackupPage) controller.backupFiles() else (0 to 0L),
            exportNote = controller.exportNote,
            exportBusy = controller.exportBusy,
            csvSaved = controller.savedCsv != null,
            importSheet = controller.importView(),
            codeImport = controller.codeImportView(),
            openedWithKey = controller.openedWithKey,
            minPassphrase = controller.minPassphrase,
            checkingKey = controller.checkingKey,
            keyUnconfirmed = controller.keyUnconfirmed,
            keyWaiting = controller.keyWaiting,
            checkingPicture = controller.checkingPicture,
            pictureOffered = controller.pictureOffered,
            keyNotSaved = controller.keyNotSaved,
            twoDevices = controller.twoDevices,
            oneStep = controller.oneStep,
            replacing = controller.replacing,
            oneDevice = controller.oneDevice,
            sharedHere = controller.sharedHere(),
            backupDue = controller.backupDue,
            lastBackupAt = controller.lastBackupAt,
            autoBackup = controller.autoBackup != null,
            autoBackupFolder = controller.autoBackupFolder,
            autoBackupFailed = controller.autoBackupFailed,
            mainOneDevice = v == null && facts.mainOneDevice,
        )
    }

    private fun render() {
        val s = controller.screen
        if (s != Screen.Scan) stopScanner()
        // The screen stays on (APP-UI.md "Screen stays on") from start to finish of anything where the user
        // may be at another device: unlock, setup, Add device, sharing, emergency key, code asks. Never on
        // the home, the list, Settings or a detail, unless a sync is moving data.
        val keepOn = s == Screen.VaultName || s == Screen.AddVault || s == Screen.Scan || controller.midFlow() ||
            s == Screen.ExportKey || s is Screen.EmergencyKeyCode || s is Screen.KeyPicture || s is Screen.PictureMadeOn ||
            s == Screen.SaveKey || s is Screen.CheckKey || s is Screen.CheckPassphrase || s is Screen.RemoveWatch ||
            s is Screen.AddWatch || s == Screen.SpareKey || s is Screen.NeedCode
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Screens that show passwords, a QR secret or a vault's name are kept out of
        // screenshots and recents. Debug builds may be captured, to check the UI on a device.
        // The share QR and "Share with <name>?" name no vault and hold no login, so they are not secret
        // (the lists of logins, in the vault and in Settings, are).
        val secret = s is Screen.Home || s is Screen.Inbox || s is Screen.AddLocked || s is Screen.AddItemLocked || s is Screen.Detail || s is Screen.Site || s is Screen.Edit ||
            s is Screen.Pending || s is Screen.AddCode || s is Screen.ShowCode || s == Screen.VaultList || s is Screen.AddFile || s is Screen.Preview || s == Screen.Camera ||
            s == Screen.VaultName || s is Screen.Result || s == Screen.SettingsPage || s == Screen.SharingPage || s is Screen.SharingKind || s is Screen.SharingMember || s == Screen.Health || s == Screen.ActivityPage || s == Screen.BackupPage || s == Screen.ImportPage || s == Screen.CodeImportPage || (s is Screen.Busy && s.hint != null) ||
            s == Screen.ExportKey || s is Screen.EmergencyKeyCode || s is Screen.OpenKey || s is Screen.KeyPicture || s is Screen.OpenPicture ||
            s is Screen.RemoveWatch || s == Screen.AddVault || s == Screen.RenameVault || s == Screen.SaveKey || s is Screen.CheckKey || s is Screen.CheckPassphrase
        if (secret && !BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (s == Screen.SettingsPage && keyStorageLabel == null) {
            io.execute {
                val label = keyStorage().label
                runOnUiThread { keyStorageLabel = label; render() }
            }
        }
        state = snapshot()
    }

    // ------------------------------------------------------------ camera

    private fun startScanner() {
        val pv = preview ?: return
        if (scanner != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        scanner = QrScanner(this, this, pv) { qr ->
            stopScanner()
            controller.scanned(qr)
        }.also { it.start() }
    }

    private fun stopScanner() {
        scanner?.stop()
        scanner = null
    }

    /**
     * An inline camera that reads a one-time-code QR for the Add/Edit form.
     * Separate from the pairing scanner: it accepts `otpauth://` codes and
     * reports a parsed [Totp] (or null if the code could not be parsed). Its
     * own `QrScanner` lives with the AndroidView and stops when it leaves.
     */
    @Composable
    private fun TotpCameraHost(onResult: (Totp?) -> Unit) {
        var granted by remember {
            mutableStateOf(
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            )
        }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
        LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
        if (granted) Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    val pv = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
                    val sc = QrScanner(
                        this@MainActivity, this@MainActivity, pv,
                        accept = { it.startsWith("otpauth://", ignoreCase = true) },
                    ) { qr -> onResult(runCatching { parseOtpauth(qr) }.getOrNull()) }
                    pv.tag = sc
                    pv.post { sc.start() }
                    pv
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { pv -> (pv.tag as? QrScanner)?.stop() },
            )
            com.vulti.app.ui.GalleryButton(Modifier.align(Alignment.BottomStart).padding(12.dp)) { qr ->
                onResult(runCatching { parseOtpauth(qr) }.getOrNull())
            }
        }
    }

    // ----------------------------------------------------------- actions

    /** The system's "Remove animations": the logos swap with no motion. */
    private fun reduceMotion(): Boolean = try {
        android.provider.Settings.Global.getFloat(contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (e: Exception) { false }

    private val actions = object : Actions {
        override fun makeNewIdentity() = controller.makeNewIdentity()
        private val c get() = controller
        override fun back() = c.back()
        override fun home() = c.home()
        override fun cancel() = c.cancel()
        override fun startScan() = c.startScan()
        override fun switchHome() = c.switchHome()
        override fun retryStorage() = c.retryStorage()
        override fun setStorageAside() = c.setStorageAside()
        override fun removeUnopened() = c.removeUnopened()
        override fun addAnotherVault(scan: Boolean) = c.addAnotherVault(scan)
        override fun setColour(colour: String) { c.setColour(colour) }
        override fun colourPicked() = c.colourPicked()
        override fun startUnlock() = c.startUnlock()
        override fun unlock(name: String, error: (String) -> Unit) = c.unlock(name, error)
        override fun get(site: String, decoy: Boolean) = c.get(site, decoy)
        override fun showCode(host: String, username: String) = c.showCode(host, username)
        override fun denyCode(host: String, username: String) = c.denyCode(host, username)
        override fun shareCode(host: String, username: String) = c.shareCode(host, username)
        override fun sendAskCode(id: String) = c.sendAskCode(id)
        override fun declineAsk(id: String) = c.declineAsk(id)
        override fun askOwnerCode(host: String, username: String) = c.askOwnerCode(host, username)
        override fun myAsk(id: String) = c.myAsk(id)
        override fun sharedByName() = c.sharedBy() ?: ""
        override fun openAddLocked(site: String) = c.openAddLocked(site)
        override fun openAddItemLocked(kind: String, preset: Map<String, String>) = c.openAddItemLocked(kind, preset)
        override fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit,
                                    photos: List<com.vulti.app.ui.ScanPhoto>) =
            c.saveLockedItem(kind, title, fields, notes, error, photos)
        override fun editSharedNote(note: FoundLogin) = c.openEditSharedNote(note)
        override fun saveSharedNote(title: String, text: String, error: (String) -> Unit) = c.saveSharedNote(title, text, error)
        override fun editLocked(login: FoundLogin) =
            c.openAddLocked(login.site, login.username, login.password, edit = true, totp = login.totp, notes = login.notes,
                shared = login.shared)
        override fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?,
                                loginPage: String, error: (String) -> Unit) =
            c.saveLocked(site, username, password, notes, toShared, loginPage, error)
        override fun openDetail(id: String) = c.openDetail(id)
        override fun openSitePage(host: String) = c.openSitePage(host)
        override fun openEdit(id: String?) = c.openEdit(id)
        override fun openPending() = c.openPending()
        override fun openSettings() = c.openSettings()
        override fun openActivity() = c.openActivity()
        override fun openBackup() = c.openBackup()
        override fun openHelp(kind: com.vulti.engine.HelpPages.Kind, topic: String?) = c.openHelp(kind, topic)
        override fun openInbox() = c.openInbox()
        override fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                               loginPage: String, secondFactor: uniffi.vulti_ffi.SecondFactor?, label: String?, altSites: String?,
                               error: (String) -> Unit) =
            c.saveEntry(id, site, username, password, notes, quick, totp, loginPage, secondFactor, label, altSites, error)
        override fun openNewItem(kind: String, preset: Map<String, String>) = c.openNewItem(kind, preset)
        override fun retire(id: String) = c.setRetired(id, true)
        override fun usageOf(id: String) = c.usageOf(id)
        override fun restore(id: String) = c.setRetired(id, false)
        override fun setLabel(id: String, label: String) = c.setLabel(id, label)
        override fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit) =
            c.saveItem(id, kind, title, fields, notes, null, emptyList(), error)
        override fun saveNote(id: String?, title: String, text: String, saved: (String) -> Unit) = c.saveNote(id, title, text, saved)
        override fun deleteQuietly(ids: List<String>) = c.deleteQuietly(ids)
        override fun notePicture(id: String, done: (ByteArray?) -> Unit) = c.notePicture(id, done)
        override fun pickNotePicture(done: (String) -> Unit) = c.pickNotePicture(done)
        override fun saveItemWithPhotos(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                                        keep: List<String>, photos: List<com.vulti.app.ui.ScanPhoto>, error: (String) -> Unit) =
            c.saveItem(id, kind, title, fields, notes, keep, photos, error)
        override fun openPhoto(id: String) = c.openPhoto(id)
        override fun photoThumb(id: String, px: Int) = c.photoThumb(id, px)
        override fun filePeek(id: String, px: Int) = c.filePeek(id, px)
        override fun pickFile() = c.pickFile()
        override fun takePhoto() = c.takePhoto()
        override fun pickPhotos() = c.pickPhotos()
        override fun saveFile(id: String?, label: String, notes: String, error: (String) -> Unit) = c.saveFile(id, label, notes, error)
        override fun openFile(id: String) = c.openFile(id)
        override fun exportFile(id: String) = c.exportFile(id)
        override fun sharedFileHere(ref: uniffi.vulti_ffi.FileRef) = c.sharedFileHere(ref)
        override fun openSharedFile(ref: uniffi.vulti_ffi.FileRef, note: (String) -> Unit) = c.openSharedFile(ref, note)
        override fun exportSharedFile(ref: uniffi.vulti_ffi.FileRef) = c.exportSharedFile(ref)
        override fun delete(id: String) = c.delete(id)
        override fun resolve(p: PendingSave, r: SaveResolution) = c.resolve(p, r)
        override fun lock() = c.lockPressed()
        override fun setQuery(q: String) { c.query = q; render() }
        override fun setSort(s: Sort) { c.sort = s; render() }
        override fun setKind(k: Kind) { c.kind = k; render() }
        override fun setFilesMode(on: Boolean) { c.filesMode = on; render() }
        override fun openFolder(path: String) { c.fileFolder = path; render() }
        override fun newFolder(path: String) = c.newFolder(path)
        override fun renameFolder(from: String, to: String) = c.renameFolder(from, to)
        override fun deleteFolder(path: String) = c.deleteFolder(path)
        override fun moveFile(id: String, folder: String) = c.moveFile(id, folder)
        override fun setDecoyOnly(on: Boolean) { c.decoyOnly = on; if (on) { c.sharedOnly = false; c.withMeOnly = false }; render() }
        override fun setSharedOnly(on: Boolean) { c.sharedOnly = on; if (on) { c.decoyOnly = false; c.withMeOnly = false }; render() }
        override fun setWithMeOnly(on: Boolean) {
            c.withMeOnly = on
            if (on) { c.decoyOnly = false; c.sharedOnly = false; if (c.sharedSites == null) c.loadSharedSites() }
            render()
        }
        override fun setShared(id: String, on: Boolean) = c.setShared(id, on)
        override fun setShareKind(kind: String, on: Boolean) = c.setShareKind(kind, on)
        override fun setShareEverything(on: Boolean) = c.setShareEverything(on)
        override fun openSharing() = c.openSharing()
        override fun openSharingKind(kind: String) = c.openSharingKind(kind)
        override fun openMemberKind(member: String, kind: String) = c.openSharingKind(kind, member)
        override fun openSharingMember(member: String) = c.openSharingMember(member)
        override fun setOwnChoice(member: String, same: Boolean) = c.setOwnChoice(member, same)
        override fun setMemberShareKind(member: String, kind: String?, on: Boolean) = c.setMemberShareKind(member, kind, on)
        override fun setMemberShared(member: String, id: String, on: Boolean) = c.setMemberShared(member, id, on)
        override fun removeMember(id: String) = c.removeMember(id)
        override fun setAskFirst(member: String, on: Boolean) = c.setAskFirst(member, on)
        override fun openBotAlways(member: String) = c.openBotAlways(member)
        override fun setAlwaysAvailable(member: String, id: String, on: Boolean) = c.setAlwaysAvailable(member, id, on)
        override fun openGrant(member: String, grant: String) = c.openGrant(member, grant)
        override fun endLoginAccess(grant: String) = c.endLoginAccess(grant)
        override fun allowLoginAsk(ids: Set<String>, minutes: Int) = c.allowLoginAsk(ids, minutes)
        override fun declineLoginAsk() = c.declineLoginAsk()
        override fun closeLoginAsk() = c.closeLoginAsk()
        override fun reviewLoginAsk() = c.reviewLoginAsk()
        override fun startShare() = c.startShareHost()
        override fun showLinkCode() = c.startLinkHost()
        override fun answerShare(share: Boolean) = c.answerShare(share)
        override fun answerRefresh(yes: Boolean) = c.answerRefresh(yes)
        override fun leave() = c.leave()
        override fun setInDecoy(id: String, on: Boolean) = c.setInDecoy(id, on)
        override fun setDecoyRetired(on: Boolean) = c.setDecoyRetired(on)
        override fun addCode(id: String, totp: Totp) = c.addCode(id, totp)
        override fun newLoginWithCode(totp: Totp) = c.newLoginWithCode(totp)
        override fun setRemindUnsynced(on: Boolean) { c.remindUnsynced = on; render() }
        override fun setIrohTrial(on: Boolean) { IrohTrial.setOn(this@MainActivity, on); render() }
        override fun deleteVault() = c.deleteVault()
        override fun addDevice() = c.addDevice()
        override fun askAddDevice() = c.askAddDevice()
        override fun addWatch() = c.addWatch()
        override fun skipWatch() = c.skipWatch()
        override fun makeSpare() = c.makeSpare()
        override fun watchSetupDone() = c.watchSetupDone()
        override fun removeWatch(w: WatchRow) = c.removeWatch(w)
        override fun openKey() = c.openKey()
        override fun watchFor(piece: Totp) = c.watchFor(piece)
        override fun shownThere(piece: Totp) = c.shownThere(piece)
        override fun askWatchCode(piece: Totp, done: (Totp?) -> Unit) = c.askWatchCode(piece, done)
        override fun replaceDevice(name: String) = c.replaceDevice(name)
        override fun keepDevice(id: Int) = c.keepDevice(id)
        override fun saveBackup(withFiles: Boolean) = c.saveBackup(withFiles)
        override fun restoreBackup() = c.restoreBackup()
        override fun chooseAutoBackup() = c.chooseAutoBackup()
        override fun stopAutoBackup() = c.stopAutoBackup()
        override fun exportCsv() = c.exportCsv()
        override fun doneWithCsv(delete: Boolean) = c.doneWithCsv(delete)
        override fun pickPasswords() = c.pickPasswords()
        override fun openRenameVault() = c.openRenameVault()
        override fun renameVault(name: String, again: String, error: (String) -> Unit) = c.renameVault(name, again, error)
        override fun confirmImport() = c.confirmImport()
        override fun discardImportFile() = c.discardImportFile()
        override fun beginCodeImport() = c.beginCodeImport()
        override fun scanCode(text: String) = c.scanCode(text)
        override fun pickCodeExport() = c.pickCodeExport()
        override fun confirmCodeImport(choice: Map<Int, String>) = c.confirmCodeImport(choice)
        override fun openExportKey() = c.openExportKey()
        override fun exportKey(passphrase: String, repeat: String, error: (String) -> Unit) = c.exportKey(passphrase, repeat, error)
        override fun openWithKey(text: String, passphrase: String, vaultName: String, error: (String) -> Unit) =
            c.openWithKey(text, passphrase, vaultName, error)
        override fun saveKeyImage() = c.saveKeyImage()
        override fun saveKeyFile() = c.saveKeyFile()
        override fun exportPicture() = c.exportPicture()
        override fun anotherPicture() = c.anotherPicture()
        override fun uploadKeyPicture() = c.uploadKeyPicture()
        override fun galleryKeyPicture(index: Int) = c.galleryKeyPicture(index)
        override fun choosePicture() = c.choosePicture()
        override fun openWithPicture(vaultName: String, error: (String) -> Unit) = c.openWithPicture(vaultName, error)
        override fun openAddVault() = c.openAddVault()
        override fun addVault(name: String, devices: Int, error: (String) -> Unit) = c.addVault(name, devices, error)
        override fun makeKey(picture: Boolean, passphrase: String, repeat: String, error: (String) -> Unit) =
            c.makeKey(picture, passphrase, repeat, error)
        override fun savedOnOtherDevice() = c.savedOnOtherDevice()
        override fun checkKey() = c.checkKey()
        override fun nextKey() = c.nextKey()
        override fun backupStepDone() = c.backupStepDone()
        override fun makeNewKeys() = c.makeNewKeys()
        override fun backupNotNow() = c.backupNotNow()
        override fun restoreChooseBackup() = c.restoreChooseBackup()
        override fun cancelRestore() = c.cancelRestore()
        override fun checkScan() = c.checkScan()
        override fun checkChoosePicture() = c.checkChoosePicture()
        override fun checkPassphrase(text: String, passphrase: String) = c.checkPassphrase(text, passphrase)
        override fun copy(text: String, secret: Boolean) { Clip.copy(this@MainActivity, text, secret); feel(Feel.TAP) }
        override fun sendText(text: String) {
            try { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)) }
            catch (_: ActivityNotFoundException) {}
        }
        override fun usedLogin(site: String, username: String) = c.usedLogin(site, username)
        override fun pickedLogin(login: FoundLogin, sent: (Boolean) -> Unit) = c.pickedLogin(login, sent)
        override fun openHealth() = c.openHealth()
        override fun setBreachCheck(on: Boolean) { c.breachCheck = on; render() }
        override fun retryBreachCheck() = c.retryBreachCheck()
        override fun openSite(url: String) {
            // The default browser. Leaving Vulti locks it, as always on a phone.
            try { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            catch (_: android.content.ActivityNotFoundException) {}
        }
    }
}
