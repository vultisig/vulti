// What the screens show and what they can ask for. MainActivity fills these
// from Controller; the debug-only demo fills them from made-up data.
package com.vulti.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import com.vulti.app.Controller
import com.vulti.app.Screen
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PasswordHealth
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.Totp
import com.vulti.engine.say
import com.vulti.engine.shown
import com.vulti.engine.tr

@Immutable
data class UiState(
    val screen: Screen,
    /** The vaults on this phone: the colour in front, the other one's logo, (+), the colour picker. */
    val homes: HomesUi = HomesUi(),
    val entries: List<Entry> = emptyList(),
    val pending: List<PendingSave> = emptyList(),
    /** The unlocked vault has its first contents (false: still waiting for them). */
    val ready: Boolean = true,
    /** The linked device's name, or null when not linked. */
    val linkedTo: String? = null,
    val syncedAtMs: Long = 0,
    /** Getting the vault's records from the linked device: the progress bar. */
    val fetching: com.vulti.engine.Fetching? = null,
    val onWifi: Boolean = true,
    val query: String = "",
    val sort: Sort = Sort.NAME,
    /** All / Logins / Files; offered when the vault holds a file. */
    val kind: Kind = Kind.ALL,
    /** The list's "Files" side (the file explorer) is open; else Passwords. */
    val filesMode: Boolean = false,
    /** The folder the explorer shows ("" for the top). */
    val fileFolder: String = "",
    /** Every folder: those files sit in, their parents, and the empty ones made on this phone. */
    val fileFolders: Set<String> = emptySet(),
    /** Blob ids that are on this device: a file shows "On this device" and can be opened. */
    val held: Set<String> = emptySet(),
    /** What Open shows on the preview screen; in memory only. */
    val preview: FilePreview? = null,
    /** The locked home offers Get and Add: a main vault, or logins someone shared with this phone. */
    val hasMain: Boolean = false,
    /** Saves made while locked that have not joined their vault yet: the locked home's label. */
    val unsynced: Int = 0,
    /** Changes on the other devices this locked phone has not seen yet (SPEC.md 6.26): "2 changes from your other devices". */
    val news: Int = 0,
    /** The devices and people a session is open with right now: the Inbox's "Connection" lines. */
    val connections: List<com.vulti.engine.Connections.Peer> = emptyList(),
    /** The devices this one keeps trying and has no session with, and what became of the last try. */
    val connectionsWaiting: List<com.vulti.engine.Connections.Waiting> = emptyList(),
    /** While the Inbox is open: the saves still waiting (no key), so rows go as they reach the vault. */
    val inboxRefs: Set<String>? = null,
    /** A quick-store rebuild has run for over a second: the list shows a spinner. */
    val quickBuilding: Boolean = false,
    /** A locked Get is looking up (after the fingerprint): Get shows a spinner. */
    val getting: Boolean = false,
    /** A vault of this phone's own (not only shared logins). */
    val hasOwnVault: Boolean = false,
    /** Known to hold no vault: the locked home shows only Scan and Add vault (nothing to unlock). */
    val noVault: Boolean = false,
    /** The launch self-check (IdentityCheck): this phone's key is gone or is not the one its other devices pinned. */
    val identityProblem: String? = null,
    /** The key is gone: the line offers Make a new key. */
    val identityLost: Boolean = false,
    /** The unlocked vault's name (Settings). Never saved: it is gone at lock. */
    val vaultName: String? = null,
    /** Ids of what the decoy shows: the logins marked "Show in decoy", and the retired ones with [decoyRetired]. (Nothing here says which vault is open: the screens are the same.) */
    val decoyIds: Set<String> = emptySet(),
    /** Settings, "Use retired logins as decoy": every retired login shows in the decoy, and its own switch is disabled. */
    val decoyRetired: Boolean = false,
    /** Recent (APP-UI.md "Long lists"): entry id to when its detail was opened on this device, in this vault. */
    val recent: Map<String, Long> = emptyMap(),
    /** Each opened entry's last use before this open (0: none known), for the detail's "Last used". */
    val usedBefore: Map<String, Long> = emptyMap(),
    /** The filter pill is on "decoy": the list shows only what is in the decoy. */
    val decoyOnly: Boolean = false,
    /** Ids of what other people get, of any kind (APP-UI.md "Sharing"): the "shared" row label, the switch, the filter. */
    val sharedIds: Set<String> = emptySet(),
    /** Passkeys shown with their login: what the lists show of [entries], and each login's passkey entries. */
    val passkeys: com.vulti.engine.PasskeyFolds = com.vulti.engine.PasskeyFolds.NONE,
    /** The filter pill is on "shared". Never together with [decoyOnly]. */
    val sharedOnly: Boolean = false,
    /**
     * The Sharing pane's kinds, switches and counts, and which entries can be
     * shared at all. While an entry's kind is switched on it is shared anyway
     * and its own controls are disabled.
     */
    val sharing: com.vulti.engine.Sharing.View = com.vulti.engine.Sharing.View(emptyMap(), emptySet(), null),
    /** On a member's page and its kind lists: what that member gets. */
    val memberSharing: com.vulti.engine.Sharing.View? = null,
    /** "Shared with" (the shared filter and Settings), each with its `lastSeen` and `synced`. */
    val members: List<SharedMember> = emptyList(),
    /** Bots' Allows running now (SPEC.md 6.33; no passwords): each bot's page lists its own, with End access. */
    val loginGrants: List<com.vulti.engine.RunningGrant> = emptyList(),
    /** On a bot's page and its Always available list: the logins it gets, A to Z. */
    val botLogins: List<com.vulti.engine.BotLogin> = emptyList(),
    /** `sharedDigest` of what each member gets now, by member id: compared with its `synced` for its status. */
    val memberDigests: Map<String, String> = emptyMap(),
    /** This phone is a member: whose logins it holds ("with me", and Leave). */
    val sharedBy: String? = null,
    /** A member: when its owner's logins last came, by a scan or automatic sync (ms; 0 = not known): "Updated <time>". */
    val sharedUpdatedMs: Long = 0,
    /** Settings, "Remind me about unsynced passwords" (this device only). */
    val remindUnsynced: Boolean = true,
    /** Settings, "Use iroh as well as tailcat" (this device only); null: iroh is not in this build, so nothing is shown. */
    val irohTrial: Boolean? = null,
    /** Under that switch: this device's count of which of the two connected first, one line each. */
    val irohLines: List<String> = emptyList(),
    /** The pill is on "with me": the sites someone shared with this phone. */
    val withMeOnly: Boolean = false,
    /** Those sites, names only; null until loaded. */
    val sharedSites: List<String>? = null,
    /** No package to list them from: scan the owner's code again. */
    val sharedSitesMissing: Boolean = false,
    /** Setup and Add device: who has joined, for the three-dot picture. */
    val join: com.vulti.engine.JoinProgress? = null,
    /** Settings: each device of the vault and when it last synced. */
    val devices: List<DeviceRow> = emptyList(),
    /** Settings: the watches that help this vault (APP-UI.md "Co-signers"). */
    val watches: List<com.vulti.app.WatchRow> = emptyList(),
    /** A watch is paired that does not help this vault yet: Add again. */
    val canAddWatch: Boolean = false,
    /** Add vault: phone + watch + code can be chosen (a watch is paired). */
    val watchSetup: Boolean = false,
    /** Setting up phone + watch + code: its key screens' own words. */
    val settingUpWatch: Boolean = false,
    /** The locked home's one-device main vault has a watch: Unlock asks it, not for the key. */
    val hasWatch: Boolean = false,
    /** The month card (SPEC.md 6.37), on the list and under Settings' devices: devices unseen for 30 days. */
    val lostDevices: List<LostDevice> = emptyList(),
    /** Settings, Activity: newest first. */
    val activity: List<ActivityRow> = emptyList(),
    /** "StrongBox" / "TEE" / "Software"; null until known. */
    val keyStorage: String? = null,
    /** Password health of the unlocked vault (HealthScreens.kt); null while locked. */
    val health: PasswordHealth? = null,
    /** Settings: the breach check is on. */
    val breachCheck: Boolean = false,
    /** The breach check is on and some passwords could not be checked. */
    val breachIncomplete: Boolean = false,
    /** Settings, Backup and export: the files a backup would hold (how many, bytes). */
    val backupFiles: Pair<Int, Long> = 0 to 0L,
    /** The line under Backup and export: what the last backup, restore or CSV did. */
    val exportNote: String? = null,
    /** A backup, restore or CSV is being written or read. */
    val exportBusy: Boolean = false,
    /** A CSV was just saved: ask whether to delete it. */
    val csvSaved: Boolean = false,
    /** "+", Import Passwords: the import page's contents; null when it is not open. */
    val importSheet: ImportView? = null,
    /** "+", Import Codes: the code-import page's contents; null when it is not open. */
    val codeImport: CodeImportView? = null,
    /** Opened with the emergency key: the status bar's line "Opened with your key" with Add device, in place of "Not linked". No link. */
    val openedWithKey: Boolean = false,
    /** Export emergency key: Export is enabled from this many characters. */
    val minPassphrase: Int = 8,
    /** A two-device vault's key screens: they end with Check key instead of Done. */
    val checkingKey: Boolean = false,
    /** Export emergency key: the device that did not confirm the key change, for the key screens' line; null: none. */
    val keyUnconfirmed: String? = null,
    /** Not every device has the picture yet: the key screen has no Done or Check key. */
    val keyWaiting: Boolean = false,
    /** The key being checked is a picture (else a QR). */
    val checkingPicture: Boolean = true,
    /** Setup with two devices: this device holds the picture key, so the form offers Picture (else the QR code only). */
    val pictureOffered: Boolean = true,
    /** The list's top line: the emergency key of this two-device vault is not saved (never checked). */
    val keyNotSaved: Boolean = false,
    /** The unlocked vault has two devices (SPEC.md 6.21): Settings' lines say so. */
    val twoDevices: Boolean = false,
    /** One-device setup: which key screen is on (null: not that setup). */
    val oneStep: com.vulti.app.Controller.OneStep? = null,
    /** Replace device (a two-device vault): the lost device's name while its key screens are up. */
    val replacing: String? = null,
    /** The unlocked vault is on this device alone (no Rename, no Export emergency key). */
    val oneDevice: Boolean = false,
    /** Logins are shared with this device, beside the vault in front: Delete vault removes them too, and says so. */
    val sharedHere: Boolean = false,
    /** The list's top line (one-device vaults): back up, the vault changed since the last backup. */
    val backupDue: Boolean = false,
    /** One-device vaults: when the last backup was saved (unix seconds); null: none yet. */
    val lastBackupAt: Long? = null,
    /** One-device vaults: automatic backup is on. */
    val autoBackup: Boolean = false,
    /** The folder the automatic backup goes to, by its name. */
    val autoBackupFolder: String? = null,
    /** The last automatic backup was not written: Settings says to choose the folder again. */
    val autoBackupFailed: Boolean = false,
    /** The locked home's main vault is on this device alone: "your key" in place of "your other device". */
    val mainOneDevice: Boolean = false,
    /** A dialog or menu to show open from the start ("delete", "delete-vault", "sort", "filter", "add", "row": the first row's menu, "remove-member": the first member's, "leave"); demo screens only. */
    val openDialog: String? = null,
)

/** The locked home's main vault is on this device alone (SPEC.md 6.27). */
/** The locked home's one-device main vault has a watch: Unlock asks it. */
val LocalHasWatch = androidx.compose.runtime.staticCompositionLocalOf { false }
val LocalMainOneDevice = androidx.compose.runtime.staticCompositionLocalOf { false }
/** [HomesUi.unopened], for the locked home. */
val LocalUnopened = androidx.compose.runtime.staticCompositionLocalOf { false }

interface Actions {
    /** After a lost identity, when the user asks: a new key (Keys.kt), then Add device. */
    fun makeNewIdentity() {}
    /** System back or a top-bar back arrow. False: nothing to go back to (the activity closes). */
    fun back(): Boolean
    fun home()
    fun cancel()

    fun startScan()
    /** A tap on the other vault's logo (or a swipe across the logos): it comes to the front; an open vault locks first. */
    fun switchHome() {}
    /** Storage unread, Try again: the move into homes is run again. */
    fun retryStorage() {}
    /** Storage unread, "Set aside and continue": what the move left is renamed out of the way, kept. */
    fun setStorageAside() {}
    /** "Remove this vault" ([HomesUi.unopened]), confirmed. */
    fun removeUnopened() {}
    /** (+), "Add another vault": Add vault ([scan] false) or Scan, in a second vault kept only when one is saved. */
    fun addAnotherVault(scan: Boolean) {}
    /** A colour for the vault in front. */
    fun setColour(colour: String) {}
    /** Done on "Pick a colour for this vault". */
    fun colourPicked() {}
    /** Unlock (host): opens the "Vault name" screen. */
    fun startUnlock()
    /** Host: the typed vault name; then biometrics and the QR, whatever was typed. */
    fun unlock(name: String, error: (String) -> Unit)

    /** [decoy]: Get held, which searches what the decoy vault shows. */
    fun get(site: String, decoy: Boolean = false)
    /** "<site> 2FA": approve, then the code from this device's piece and the other's. */
    fun showCode(host: String, username: String) {}
    /** Share, on a 2FA ask whose code field waits on the other device: the code fills there and the screen closes. */
    fun shareCode(host: String, username: String) {}
    /** Deny, on a 2FA ask whose code field waits on the other device: it hears there is no code. */
    fun denyCode(host: String, username: String) {}
    /** A member's ask for a code (SPEC.md 6.30): Share, after this device's approval. */
    fun sendAskCode(id: String) {}
    fun declineAsk(id: String) {}
    /** A member: ask the owner's devices for this login's code; its id, or null. */
    fun askOwnerCode(host: String, username: String): String? = null
    /** A member's ask and its answer now. */
    fun myAsk(id: String): com.vulti.engine.MyAsk? = null
    /** Who shared the logins with this device ("" if not known). */
    fun sharedByName(): String = ""
    fun openAddLocked(site: String)
    /** The locked home's "+", Card / ID / Wi-Fi / Secure note / SSH key: the item form, locked. */
    fun openAddItemLocked(kind: String, preset: Map<String, String> = emptyMap()) {}
    /** Save from the locked item form: one user check, then into the main vault's inbox. */
    fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit,
                       photos: List<ScanPhoto> = emptyList()) {}
    /** The tray, or either line of the locked home: the Inbox (one user check when it has a list to open). */
    fun openInbox() {}
    /** Locked Edit of a Get result: username, password and notes, held for approval at the next unlock. */
    fun editLocked(login: FoundLogin)
    /** Edit on a secure note someone shared with this device: its form; Save goes to the owner. */
    fun editSharedNote(note: FoundLogin) {}
    fun saveSharedNote(title: String, text: String, error: (String) -> Unit) {}
    /** [toShared]: Add's "Save to" choice; null where there is none. [loginPage]: the form's Login page field. */
    fun saveLocked(site: String, username: String, password: String, notes: String, toShared: Boolean?, loginPage: String,
                   error: (String) -> Unit)

    fun openDetail(id: String)
    /** A site row of the long list: the site page with its logins. */
    fun openSitePage(host: String) {}
    fun openEdit(id: String?)
    fun openPending()
    fun openSettings()
    /** Settings, Sharing: its own pane. */
    fun openSharing() {}
    /** The Sharing pane, a kind's row: that kind's list. */
    fun openSharingKind(kind: String) {}
    /** A member's page, a kind's row: that kind's list in its own choice. */
    fun openMemberKind(member: String, kind: String) {}
    /** "Shared with", a member's row: its page. */
    fun openSharingMember(member: String) {}
    /** A member's page: "Same as everyone else" ([same]), or its own choice. */
    fun setOwnChoice(member: String, same: Boolean) {}
    /** A member's page: a kind's switch (null [kind]: Everything), in its own choice. */
    fun setMemberShareKind(member: String, kind: String?, on: Boolean) {}
    /** A member's kind list: an entry's switch, in its own choice. */
    fun setMemberShared(member: String, id: String, on: Boolean) {}
    /** Settings, Activity. */
    fun openActivity() {}
    /** Settings, Backup and export. */
    fun openBackup() {}
    /** Settings, About: Docs, Privacy or Terms; [topic] a Docs topic. */
    fun openHelp(kind: com.vulti.engine.HelpPages.Kind, topic: String? = null) {}
    /**
     * [loginPage]: the form's Login page field, as typed ("" for none). [secondFactor]: the form's other two-factor, null for none.
     * [label]: the form's label (`loginLabels`, "" for none); null keeps the login's own.
     */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                  loginPage: String, secondFactor: uniffi.vulti_ffi.SecondFactor? = null, label: String? = null, altSites: String? = null,
                  error: (String) -> Unit)
    /** "+", Card / ID / Wi-Fi / Secure note / SSH key: the item form for [kind]. */
    fun openNewItem(kind: String, preset: Map<String, String> = emptyMap()) {}
    /** Login [id]'s uses and their line, for its detail (SPEC.md 6.28); null while locked. */
    fun usageOf(id: String): Pair<uniffi.vulti_ffi.EntryUsage, String?>? = null
    /** Retire login [id] (SPEC.md 6.28): out of the list, Get and AutoFill, kept under Retired. */
    fun retire(id: String) {}
    /** Restore a retired login to the list. */
    fun restore(id: String) {}
    /** The detail's Label menu: login [id] gets [label] (`loginLabels`, "" for none), saved at once. */
    fun setLabel(id: String, label: String) {}
    /** Save from an item's form: id == null adds a new item of [kind]; otherwise Edit (title, fields, notes). */
    fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String, error: (String) -> Unit) {}
    /** A note's page (APP-UI.md "Notes"): adds or edits the note and stays on the page; [saved] gets its id. */
    fun saveNote(id: String?, title: String, text: String, saved: (String) -> Unit) {}
    /** Deletes these entries and stays where it is (an emptied note, pictures it no longer shows). */
    fun deleteQuietly(ids: List<String>) {}
    /** A note's picture, opened in memory; null when it is not on this device. */
    fun notePicture(id: String, done: (ByteArray?) -> Unit) { done(null) }
    /** The photo picker for a note: the photo is cleaned and sealed in Note pictures; [done] gets its file entry's id. */
    fun pickNotePicture(done: (String) -> Unit) {}
    /**
     * Save a card or ID with its photos: [keep] the photo entries it had that stay, [photos] the
     * new ones (each a photo file entry in "Scans"); a photo it had and not in [keep] is deleted.
     */
    fun saveItemWithPhotos(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                           keep: List<String>, photos: List<ScanPhoto>, error: (String) -> Unit) {}
    /** A card's or ID's photo [id]: shown as any opened photo. */
    fun openPhoto(id: String) {}
    /** Photo entry [id], [px] on its longest side; null when not on this device. Call off the main thread. */
    fun photoThumb(id: String, px: Int): android.graphics.Bitmap? = null
    /** A file's preview for its detail, [px] wide at most; null when it is not on this device or has none. Off the main thread. */
    fun filePeek(id: String, px: Int): FilePeek? = null
    /** "+", File: the system file picker; then the Add form (or "Too large. 16 MB at most"). */
    fun pickFile()
    /** "+", Take Photo: the camera inside Vulti; then the file form for the photo. */
    fun takePhoto()
    /** "+", Choose from Photos: the system photo picker (several). One photo opens the file form; several are each saved. */
    fun pickPhotos()
    /** Save from the file form: id == null adds the picked file; otherwise Edit (label and notes only). */
    fun saveFile(id: String?, label: String, notes: String, error: (String) -> Unit)
    fun openFile(id: String)
    /** The system "save as" dialog, prefilled with the file's name. */
    fun exportFile(id: String)
    /** A file shared with this device, found by a locked Get: its blob is here, so Open and Save… work. */
    fun sharedFileHere(ref: uniffi.vulti_ffi.FileRef): Boolean = false
    /** Open on a shared file: shown inside Vulti, with no unlock. [note]: one line when it cannot be ("No preview. Use Export"). */
    fun openSharedFile(ref: uniffi.vulti_ffi.FileRef, note: (String) -> Unit) {}
    /** Save… on a shared file: the "save as" dialog, as a file's Export. */
    fun exportSharedFile(ref: uniffi.vulti_ffi.FileRef) {}
    fun delete(id: String)
    fun resolve(p: PendingSave, r: SaveResolution)
    fun lock()

    fun setQuery(q: String)
    fun setSort(s: Sort)
    fun setKind(k: Kind)
    /** "Passwords | Files": the Files side (true), the file explorer. */
    fun setFilesMode(on: Boolean) {}
    /** The explorer opens folder [path] ("" for the top). */
    fun openFolder(path: String) {}
    /** New Folder: [path] (already checked with FileTree.named) as an empty folder. */
    fun newFolder(path: String) {}
    /** Rename: folder [from] becomes [to], with what is inside it. */
    fun renameFolder(from: String, to: String) {}
    /** Delete (after its confirmation): what folder [path] holds moves up one level. */
    fun deleteFolder(path: String) {}
    /** Move to: file [id] into [folder] ("" for the top). */
    fun moveFile(id: String, folder: String) {}
    /** The filter pill: false = the vault (everything), true = decoy (only what is in the decoy). */
    fun setDecoyOnly(on: Boolean)
    /** "Show in decoy" on a login's detail; Add to decoy / Remove from decoy on its row. No confirmation. */
    fun setInDecoy(id: String, on: Boolean)
    /** Settings, "Use retired logins as decoy". */
    fun setDecoyRetired(on: Boolean) {}
    /** The filter pill's "shared" segment (true), or back to the vault (false). */
    fun setSharedOnly(on: Boolean) {}
    /** The pill's "with me" segment (true), or back to the vault (false). */
    fun setWithMeOnly(on: Boolean) {}
    /** Share / Stop sharing on an entry's row; the "Shared" switch on its detail. No confirmation. */
    fun setShared(id: String, on: Boolean) {}
    /** A kind's switch in the Sharing pane ("login" is Logins). */
    fun setShareKind(kind: String, on: Boolean) {}
    /** The pane's Everything switch. */
    fun setShareEverything(on: Boolean) {}
    /** Remove from "Shared with", after its confirmation. */
    fun removeMember(id: String) {}
    /** A bot's page (SPEC.md 6.33): Logins, Ask first ([on]) or Always available. */
    fun setAskFirst(member: String, on: Boolean) {}
    /** Under Ask first: the Always available row's list; there, one login's switch. */
    fun openBotAlways(member: String) {}
    fun setAlwaysAvailable(member: String, id: String, on: Boolean) {}
    /** A grant running: its logins; and End access (no confirmation). */
    fun openGrant(member: String, grant: String) {}
    fun endLoginAccess(grant: String) {}
    /** A bot's ask for logins: Allow the ticked [ids] for [minutes], after the user check (none ticked: Decline). */
    fun allowLoginAsk(ids: Set<String>, minutes: Int) {}
    fun declineLoginAsk() {}
    /** Back from the ask: set aside on this device. */
    fun closeLoginAsk() {}
    /** On a locked phone, Review: one user check, then who asks and for what ([Screen.LoginAsk]). */
    fun reviewLoginAsk() {}
    /** "Share with a phone": the share QR. */
    fun startShare() {}
    /** A tap on the link status: the open vault shows its unlock code again, for another device to open too. */
    fun showLinkCode() {}
    /** "Share with <name>?": Share (true) or Don't. */
    fun answerShare(share: Boolean) {}
    /** Continue / Cancel on "<name> will refresh its key". */
    fun answerRefresh(yes: Boolean) {}
    /** A member's Leave, after its confirmation. */
    fun leave() {}
    /** An otpauth:// link's code onto login [id] (replacing any code it had). */
    fun addCode(id: String, totp: Totp) {}
    /** The + form, prefilled from an otpauth:// link. */
    fun newLoginWithCode(totp: Totp) {}
    /** Settings, "Remind me about unsynced passwords". */
    fun setRemindUnsynced(on: Boolean) {}
    /** Settings, "Use iroh as well as tailcat". */
    fun setIrohTrial(on: Boolean) {}
    fun deleteVault()
    /** Settings, Add device: replace a lost device. */
    fun addDevice() {}
    /** The same, but first which: a watch, or a phone or computer (only when a watch can be added). */
    fun askAddDevice() = addDevice()
    fun addWatch() {}
    /** Phone + watch + code: Not now on the watch, then Make a spare key, or Not now on it. */
    fun skipWatch() {}
    fun makeSpare() {}
    fun watchSetupDone() {}
    fun removeWatch(w: com.vulti.app.WatchRow) {}
    /** Open with your picture key. */
    fun openKey() {}
    /** The watch that can give the rest of [piece]'s code now, by name; and asking it: the whole code, or null. */
    fun watchFor(piece: Totp): String? = null
    /** The code of [piece], once shown on the other device for this Get (SPEC.md 6.23). */
    fun shownThere(piece: Totp): com.vulti.engine.ShownThere? = null
    fun askWatchCode(piece: Totp, done: (Totp?) -> Unit) = done(null)
    /** The month card's Replace device for [name]: with the emergency key in a two-device vault, else Add device. */
    fun replaceDevice(name: String) {}
    /** The month card's I still have it: no card for device [id] for 30 days. */
    fun keepDevice(id: Int) {}
    /** Settings, Save encrypted backup: the "save as" dialog, then the backup ([withFiles]: with the files' blobs). */
    fun saveBackup(withFiles: Boolean) {}
    /** Settings, Restore from backup: the system picker, then the merge. */
    fun restoreBackup() {}
    /** Back up automatically, or Change backup folder: the system folder picker, then the first backup. */
    fun chooseAutoBackup() {}
    /** Stop automatic backup. The backup file stays. */
    fun stopAutoBackup() {}
    /** Settings, Export passwords as CSV, after its warning: the "save as" dialog. */
    fun exportCsv() {}
    /** After a CSV export: Delete CSV (true) or Keep. */
    fun doneWithCsv(delete: Boolean) {}
    /** "+", Import Passwords: the system picker for a CSV, then the import page. */
    fun pickPasswords() {}
    /** The import page's Import: every new login in one save. */
    fun confirmImport() {}
    /** After an import: Delete CSV. */
    fun discardImportFile() {}
    /** "+", Import Codes: the code-import page. */
    fun beginCodeImport() {}
    /** A scanned QR (Google transfer code or otpauth:// link), or one read from a picture, on the code-import page. */
    fun scanCode(text: String) {}
    /** Import Codes: the system picker for an Aegis / 2FAS / otpauth export, then the code-import page. */
    fun pickCodeExport() {}
    /** The code-import page's Import: each code onto its login or a new one; [choice] holds the picks for codes that needed one. */
    fun confirmCodeImport(choice: Map<Int, String>) {}
    /** Settings, the vault's name, Edit: the Rename vault form. */
    fun openRenameVault() {}
    /** The form's Rename: biometrics, then every other device of the vault scans in turn. */
    fun renameVault(name: String, again: String, error: (String) -> Unit) {}
    /** Settings, Export emergency key: the passphrase form. */
    fun openExportKey() {}
    /** The form's Export: biometrics, then the codes for the two other devices. */
    fun exportKey(passphrase: String, repeat: String, error: (String) -> Unit) {}
    /** Open on the "Emergency key" screen: the scanned key [text], its passphrase and the vault name. */
    fun openWithKey(text: String, passphrase: String, vaultName: String, error: (String) -> Unit) {}
    /** Save image on the emergency key screen: into the gallery. */
    fun saveKeyImage() {}
    /** Save to Files on the emergency key screen: the system "save as" dialog. */
    fun saveKeyFile() {}
    /** The export form's Export with Picture chosen: no passphrase. */
    fun exportPicture() {}
    /** Choose another picture, on the picture key's screen: the same key, back to the choice of picture. */
    fun anotherPicture() {}
    /** Upload a picture, on the picture key's screen: the photo picker, for the picture the key is hidden in. */
    fun uploadKeyPicture() {}
    /** Gallery picture [index], on the picture key's screen: the key hidden in it. */
    fun galleryKeyPicture(index: Int) {}
    /** Choose image, on the home screen: the photo picker. */
    fun choosePicture() {}
    /** Open on the picture's "Emergency key" screen: the vault name only. */
    fun openWithPicture(vaultName: String, error: (String) -> Unit) {}
    /** Locked home of a device with no vault: Add vault (this device hosts the setup). */
    fun openAddVault() {}
    /** Add vault's Create vault: the name and 2 or 3 devices. */
    fun addVault(name: String, devices: Int, error: (String) -> Unit) {}
    /** Save your emergency key, Make key: a picture, or a QR under the passphrase. */
    fun makeKey(picture: Boolean, passphrase: String, repeat: String, error: (String) -> Unit) {}
    /** Save your emergency key, Saved on my other device: clears this device's "key not checked" flag. */
    fun savedOnOtherDevice() {}
    /** Check key, on the key screen of a two-device vault. */
    fun checkKey() {}
    /** One-device setup, Next on the QR code: the picture key. */
    fun nextKey() {}
    /** One-device setup, Not now on Back up your vault. */
    fun backupStepDone() {}
    /** Settings, Make a new code and key (one-device vault). */
    fun makeNewKeys() {}
    /** The backup line, Not now: hidden until the next unlock. */
    fun backupNotNow() {}
    /** No vault here (opening with a key), Choose backup. */
    fun restoreChooseBackup() {}
    /** No vault here, or reading the other key: Cancel. */
    fun cancelRestore() {}
    /** Scan, on the check screen. */
    fun checkScan() {}
    /** Choose image, on the check screen. */
    fun checkChoosePicture() {}
    /** The check's passphrase for a scanned QR code. */
    fun checkPassphrase(text: String, passphrase: String) {}
    fun copy(text: String, secret: Boolean)
    /** Send code…: [text] through the share sheet. */
    fun sendText(text: String) {}
    /** Something copied from a locked Get's login: it moves up in the next Get's results (after the next unlock). */
    fun usedLogin(site: String, username: String) {}
    /** A secret on a locked Get's card shown: counts as a use, as a copy does. */
    fun revealed() {}
    /**
     * A locked Get's login card shown (the only one found, or the one picked
     * from several): its piece of a 2FA code goes to the vault's other
     * devices. [sent]: true if one was there to take it.
     */
    fun pickedLogin(login: FoundLogin, sent: (Boolean) -> Unit) {}
    /** The list's "Password health". */
    fun openHealth() {}
    /** Settings: the breach check on or off. */
    fun setBreachCheck(on: Boolean) {}
    /** Health's Try again, when the breach check is incomplete. */
    fun retryBreachCheck() {}
    /** "Open site" and "Change password on site": [url] (the login page, or https://<host>/) in the default browser. */
    fun openSite(url: String) {}
}


/** A file opened inside Vulti. [close] frees it (and a PDF's memory file). */
/**
 * A photo taken on a card's or ID's form, not saved yet: the camera's JPEG and
 * how far to turn it. In memory only; Save cleans and adds it, Cancel drops it.
 */
class ScanPhoto(val jpeg: ByteArray, val rotation: Int)

sealed class FilePreview {
    open fun close() {}
    class Image(val bitmap: ImageBitmap) : FilePreview()
    class Text(val text: String) : FilePreview()
    /** Pages are rendered when they are shown. */
    abstract class Pdf(val pageCount: Int) : FilePreview() {
        abstract fun render(page: Int, widthPx: Int): Bitmap?
    }
}

/** A file's preview on its detail (APP-UI.md "Files"); a tap opens it. */
sealed class FilePeek {
    /** An image, or a PDF's first page ([page]: drawn on white, with an edge). */
    class Picture(val bitmap: ImageBitmap, val page: Boolean = false) : FilePeek()
    /** A text file's first lines. */
    class Text(val text: String) : FilePeek()
}

/** Shown under a file that is too large, instead of the form. */
val TOO_LARGE: String get() = tr("Too large. 16 MB at most")
val NO_PREVIEW: String get() = tr("No preview. Use Export")

/** A member's status (APP-UI.md "Sharing"): its `synced` against what is shared now. */
enum class ShareStatus(private val en: String) {
    UP_TO_DATE(shown("Up to date")),
    /** It holds an older set. */
    UPDATE_WAITING(shown("Update waiting")),
    NOTHING_YET(shown("Nothing received yet"));

    val label: String get() = say(en)

    companion object {
        fun of(m: SharedMember, digest: String): ShareStatus = when {
            m.synced.isEmpty() -> NOTHING_YET
            m.synced == digest -> UP_TO_DATE
            else -> UPDATE_WAITING
        }
    }
}

/** With nobody in "Shared with". */
val NOT_SHARED_YET: String get() = tr("Not shared with anyone yet")

/**
 * A "Shared with" row's second line: "Phone · Up to date · Last connected
 * 2 hours ago". [ago] words a time in ms ("2 hours ago").
 */
fun memberLine(m: SharedMember, digest: String, ago: (Long) -> String): String =
    listOfNotNull(
        if (m.kind == "mac") tr("Account here") else if (m.agent) tr("Bot") else tr("Device"),
        if (m.own) tr("Own choice") else null,
        ShareStatus.of(m, digest).label,
        if (m.lastSeen == 0uL) tr("Never connected") else tr("Last connected {0}", ago(m.lastSeen.toLong() * 1000)),
    ).joinToString(" · ")

/** A login label's name: a built-in one ("" is No label) in the device's language, the user's own words as they are. */
internal fun labelName(label: String): String =
    uniffi.vulti_ffi.loginLabelName(label).let { if (label.isEmpty() || label in uniffi.vulti_ffi.loginLabels()) say(it) else it }

/** A field's label inside a sentence ("Copy password"); German keeps its nouns' capitals. */
internal fun inSentence(label: String): String = if (com.vulti.engine.Words.language == "de") label else label.lowercase()

/** One row of Settings, Activity: what happened ([activityLine]), on which device, when. */
data class ActivityRow(val id: String, val text: String, val device: String, val atMs: Long)

/** A device of the vault unseen for a month: the card asks "Still have it?". */
data class LostDevice(val id: Int, val name: String)

/** A device of the vault in Settings. [syncedAtMs]: its last sync, null if it never recorded one. */
data class DeviceRow(val id: Int, val name: String, val syncedAtMs: Long?, val isThis: Boolean)

/**
 * The import page (APP-UI.md "Importing passwords"): [source] (the CSV's
 * name), the counts New, Already in Vulti, Repeated in the file, Empty rows
 * skipped, then the new logins as (site, username); nothing is saved before
 * Import. After it, [imported] is the number saved and the page offers
 * Delete CSV; [discarded] once it is gone. [error]: the file could not be
 * imported, and why. Not a data class: the logins must never be logged.
 */
class ImportView(
    val source: String,
    val new: Int = 0,
    val duplicates: Int = 0,
    val repeated: Int = 0,
    val unusable: Int = 0,
    val rows: List<Pair<String, String>> = emptyList(),
    val imported: Int? = null,
    val discarded: Boolean = false,
    val error: String? = null,
    val busy: Boolean = false,
) {
    fun copy(imported: Int? = this.imported, discarded: Boolean = this.discarded, error: String? = this.error, busy: Boolean = false) =
        ImportView(source, new, duplicates, repeated, unusable, rows, imported, discarded, error, busy)
    override fun toString() = "ImportView"
}

/**
 * The code-import page (APP-UI.md "Importing one-time codes"): the codes
 * gathered so far (scanned Google transfer codes one after another, a single
 * otpauth:// link, or an Aegis / 2FAS / otpauth export file) with the ones
 * skipped and why; [imported] is how many were saved once Import is tapped;
 * [error] the last scan or file that could not be read. Not a data class: the
 * codes are secrets and must never be logged.
 */
class CodeImportView(
    val gathered: com.vulti.engine.CodeImport.Gathered = com.vulti.engine.CodeImport.Gathered(),
    val imported: Int? = null,
    val error: String? = null,
    val busy: Boolean = false,
) {
    override fun toString() = "CodeImportView"
}
