// What the desktop screens show and what they can ask for (docs/APP-UI.md,
// the Mac's screens; apple/Shared/UI/RootView.swift and AppModel.swift).
// DesktopModel fills UiState and implements DesktopActions; the Compose UI
// only draws the state and calls the actions.
//
// Nothing here says which vault is open: the real vault and its decoy vault
// give the same state, word for word. A vault name is in the state only while
// that vault is unlocked (Settings), never in a locked screen.
package com.vulti.desktop.core

import com.vulti.engine.Kind
import com.vulti.engine.Sort
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.Totp
import java.nio.file.Path

/** One screen of the main window. Sheets (help, import) and the error alert sit on top of it, in [UiState]. */
sealed class Screen {
    /** Until the device key and the store are ready, at start only. A spinner. */
    object Loading : Screen()

    /**
     * Locked home. Get (a site field, "Get") and its results only when the
     * state's `hasMain`; always "Unlock" and "Scan".
     * [found]: Get's logins, each with Copy; [notFound]: "None found" with Add
     * prefilled ([com.vulti.engine.fullSite] of it); [note]: one line
     * ("Saved. Joins the vault at next unlock.", "Too many tries. Wait N minutes.").
     */
    data class Home(val found: Found? = null, val notFound: String? = null, val note: String? = null) : Screen()

    /**
     * Unlock: a "Vault name" field typed like a password (dots, an eye
     * button), "Unlock", Cancel; hint "Enter your vault name". Never
     * prefilled. Errors arrive in `formError`.
     */
    object VaultName : Screen()

    /**
     * Unlock found no vault at all on this computer: "No vault on this
     * computer", hint "Create one with that name? Have 2 phones ready, on this
     * Wi-Fi", a "Vault name again" field (the name is not shown; while it
     * differs, [DesktopActions.matchesTypedName] false: "Not the name you
     * typed before"), the warning [NAME_WARNING], "Create vault" (enabled
     * once it matches), "Scan instead", the hint [REPLACE_HINT], Cancel.
     */
    object NoVault : Screen()

    /**
     * Scan: "Hold the code up to the camera", hint "The code on your other
     * device". [camera]: a camera is open and its frames come in
     * [DesktopModel.cameraFrames]; without one, or besides it, the UI offers
     * "Open picture…" ([DesktopActions.scanImage]) and "Paste"
     * ([DesktopActions.scanClipboard]). Cancel.
     */
    data class Scan(val camera: Boolean) : Screen()

    /** A QR code to scan from this screen ([QrCodes.matrix] of [qr]), [title] above it, Cancel. */
    data class ShowCode(val title: String, val qr: String) : Screen()

    /** Working: a spinner (a tick when [done]), [title], [hint], Cancel. A blank title: the first moment of a flow. */
    data class Busy(val title: String = "", val hint: String? = null, val done: Boolean = false) : Screen()

    /** The end of a flow: a tick ([ok]) or a cross, [title], [hint], and "Done". */
    data class Result(val ok: Boolean, val title: String, val hint: String? = null) : Screen()

    /**
     * Locked Add (under "None found", or a browser's Save while locked): Site,
     * Username, Password, "Save". With [edit], the locked Edit of a Get result:
     * only a new password; [totp] is kept. [fromBrowser]: the browser waits for
     * the answer (closing the form answers "Not saved").
     */
    data class AddLocked(
        val site: String = "", val username: String = "", val password: String = "",
        val edit: Boolean = false, val totp: Totp? = null, val fromBrowser: Boolean = false,
    ) : Screen()

    // ---- unlocked

    /** The vault list: search, sort, kind filter, the name/decoy pill, link status, "+", gear, Lock. */
    object VaultList : Screen()

    /** An entry's detail. [note]: one line under a file's buttons ("No preview. Use Export", "Not exported"). */
    data class Detail(val id: String, val note: String? = null) : Screen()

    /**
     * The login form. [id] null: "+" (a new login), prefilled from the
     * fields; otherwise Edit of that entry. Site, Username, Password, Notes,
     * "Quick access" (default on), the code if [totp]. [fromBrowser]: as for [AddLocked].
     */
    data class Edit(
        val id: String?, val site: String = "", val username: String = "", val password: String = "",
        val totp: Totp? = null, val fromBrowser: Boolean = false,
    ) : Screen()

    /** "+", File, after the picker: Label (prefilled), name and size, Notes, "Save"; or with [tooLarge] only [TOO_LARGE]. */
    data class AddFile(val name: String, val size: Long, val tooLarge: Boolean = false) : Screen()

    /** Open: the file shown inside Vulti, from `UiState.preview`. Closing it drops the decrypted bytes. */
    data class Preview(val id: String) : Screen()

    /** The pending saves: each with Update, Keep both, Discard. */
    object Pending : Screen()

    /**
     * Settings: Auto-lock 1 / 5 / 15 minutes; this vault's name, "Device N of
     * 3", key storage; Rename vault; Add device with [ADD_DEVICE_LINE];
     * Browsers (AutoFill); Delete vault (type DELETE) with [DELETE_LINE].
     */
    object Settings : Screen()

    /**
     * Rename vault: "New name" and "New name again" (dots), the warning
     * [NAME_WARNING], "Rename". Errors arrive in `formError`.
     */
    object Rename : Screen()

    /** An otpauth:// link: Add code to (suggested logins, "New login with this code", all logins). */
    data class AddCode(val totp: Totp) : Screen()
}

/** Get's answer: what was asked for, and each login with its own site. */
data class Found(val site: String, val logins: List<FoundLogin>)

/** The help sheets (docs/APP-UI.md "Help sheets"), each opened from its (?). */
enum class Help {
    /** "How Vulti works": locked home. Opens by itself the first time. */
    INTRO,
    /** "Unlocking": beside the hint under Unlock. */
    UNLOCKING,
    /** "While locked": beside Get. */
    LOCKED,
    /** "Filling in browsers": Settings. Opens by itself after the first unlock. */
    BROWSERS,
    /** "Bringing passwords in": the + menu, "How to import". */
    IMPORT,
    /** "The decoy vault": beside the name / decoy pill. */
    DECOY,
    /** "Replacing a device": beside Add device. */
    REPLACING,
}

/**
 * The import sheet: [source] (the CSV's file name), the counts New
 * (`plan.entries.size`), Already in Vulti, Empty rows skipped, then the new
 * logins; "Import". After it, [imported] is the number saved and the sheet
 * offers "Move CSV to Trash" with [CSV_WARNING]; [discarded] once it is gone.
 */
data class ImportSheet(
    val source: String,
    val plan: ImportPlan,
    val imported: Int? = null,
    val discarded: Boolean = false,
    /** The CSV, for Move to Trash. Not shown. */
    val file: Path? = null,
)

/** A file opened inside Vulti, in memory only; dropped when its screen goes and at lock. */
sealed class FilePreview {
    /** PNG, JPEG, GIF, BMP, WebP bytes, for the UI to decode. */
    class Image(val bytes: ByteArray) : FilePreview()
    class Text(val text: String) : FilePreview()
}

/** One line in Settings, Browsers: where the browser host is registered. */
data class BrowserRow(val name: String, val installed: Boolean)

/** Everything the window shows. Immutable; a new one comes for every change. */
data class UiState(
    val screen: Screen = Screen.Loading,
    /** This computer has a main vault: the locked home offers Get. */
    val hasMain: Boolean = false,
    /** A vault is unlocked (the list and its screens). */
    val unlocked: Boolean = false,
    /** The unlocked vault's entries, all of them. */
    val entries: List<Entry> = emptyList(),
    /** [entries] after search, sort, kind and the decoy pill: what the list shows. */
    val visible: List<Entry> = emptyList(),
    /** Pending saves to review ([pendingTitle] for the banner). */
    val pending: List<PendingSave> = emptyList(),
    /** The unlocked vault has its first contents; false: "Waiting for your other device" under a spinner. */
    val ready: Boolean = true,
    /** The linked device's name ("Linked to <name>", green dot), or null ("Not linked", grey dot). */
    val linkedTo: String? = null,
    /** When the last delta came over the link ("Synced <time>"), 0 = never. */
    val syncedAtMs: Long = 0,
    val query: String = "",
    val sort: Sort = Sort.NAME,
    /** All / Logins / Files; offered when [hasFiles]. */
    val kind: Kind = Kind.ALL,
    /** The vault holds at least one file: the kind filter is shown. */
    val hasFiles: Boolean = false,
    /** The pill is on "decoy". */
    val decoyOnly: Boolean = false,
    /** Ids of the logins that also show in the decoy (the row's "decoy" pill, the detail's switch). */
    val decoyIds: Set<String> = emptySet(),
    /** Blob ids on this computer: a file "On this device" can be opened and exported. */
    val held: Set<String> = emptySet(),
    /** What the Preview screen shows. */
    val preview: FilePreview? = null,
    val autoLockMinutes: Int = 5,
    /** The unlocked vault's name, for Settings and the pill. Null while locked. */
    val vaultName: String? = null,
    /** "Device N of 3". */
    val deviceId: Int? = null,
    /** What protects the device key (TPM, system keyring, file). */
    val keyStorage: String? = null,
    /** Why this computer cannot keep a device key; shown on the locked home instead of Get. Null: it can. */
    val keyProblem: String? = null,
    /** Browsers the extension host was registered with. */
    val browsers: List<BrowserRow> = emptyList(),
    /** A help sheet to show, or null. */
    val help: Help? = null,
    /** The import sheet, or null. */
    val importSheet: ImportSheet? = null,
    /** An alert with one line and OK ([DesktopActions.dismissError]). */
    val error: String? = null,
    /** One line under the current form's fields ("Not a site", "Not a vault name"); cleared on every screen change. */
    val formError: String? = null,
    /** Changes when the window should come to the front (a second launch, a browser's Save). */
    val raise: Int = 0,
    /**
     * A user check is open for this reason ("Unlock vault", "Get bank.com"):
     * the window shows it, since the system dialog may not (polkit). Null: none.
     */
    val asking: String? = null,
)

/** What the screens can ask for. Every call returns at once; the answer comes as new state. */
interface DesktopActions {
    /** Back (Escape, a back arrow): one step back; from a flow, the same as Cancel. */
    fun back()
    /** Cancel on a flow, Done on a result: back to the locked home or the list. */
    fun done()
    /** Any key or mouse input in the window: restarts the auto-lock idle time. */
    fun touch()

    // ---- locked home, unlock, scan

    /** Unlock: the "Vault name" screen. */
    fun startUnlock()
    /** The vault name typed on [Screen.VaultName]; then the user check and the unlock code, whatever was typed. */
    fun unlock(typed: String)
    /** On [Screen.NoVault]: [again] is the name typed before (normalized); enables Create vault. */
    fun matchesTypedName(again: String): Boolean
    /** Create vault on [Screen.NoVault], with the name typed again. */
    fun createVault(again: String)
    /** Scan (locked home, or "Scan instead"). */
    fun startScan()
    /** A code was read (camera, picture, clipboard): text as in the QR. */
    fun scanned(text: String)
    /** "Open picture…" on the Scan screen: a picture holding a code. */
    fun scanImage(file: Path)
    /** "Paste" on the Scan screen: a code's text, or a picture, on the clipboard. */
    fun scanClipboard()

    /** Get on the locked home: the user check, then one lookup. */
    fun get(site: String)
    /** Add under "None found", prefilled with [site]. */
    fun openAddLocked(site: String)
    /** Edit on a Get result: a new password for it, held for approval at the next unlock. */
    fun editLocked(login: FoundLogin)
    /** Save on [Screen.AddLocked]: into the main vault's inbox and this computer's quick store. */
    fun saveLocked(site: String, username: String, password: String)

    // ---- unlocked

    fun openDetail(id: String)
    /** [id] null: the "+" Login form. */
    fun openEdit(id: String?)
    fun openPending()
    fun openSettings()
    fun openRename()
    /** Save on [Screen.Edit]. */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?)
    /** "+", File: the file the picker chose. Then the form, or "Too large. 16 MB at most". */
    fun filePicked(file: Path)
    /** Save on [Screen.AddFile] ([id] null: the picked file) or on a file's Edit (label and notes only). */
    fun saveFile(id: String?, label: String, notes: String)
    /** Open a file: images and text inside Vulti, anything else "No preview. Use Export". */
    fun openFile(id: String)
    /** Export: writes the decrypted file to [target], which the "save as" dialog chose. */
    fun exportFile(id: String, target: Path)
    /** Delete (after the UI's confirm). */
    fun delete(id: String)
    fun resolve(p: PendingSave, r: SaveResolution)
    /** Lock. If the quick store missed changes, one user check updates it first. */
    fun lock()

    fun setQuery(q: String)
    fun setSort(s: Sort)
    fun setKind(k: Kind)
    fun setDecoyOnly(on: Boolean)
    /** Add to decoy / Remove from decoy, "Show in decoy". Never for a file. */
    fun setInDecoy(id: String, on: Boolean)

    /** An otpauth:// link (a second launch's argument, or pasted). Locked: held until the next unlock. */
    fun receiveOtpauth(uri: String)
    /** Add code to: the code onto login [id], replacing any it had. */
    fun addCode(id: String, totp: Totp)
    /** "New login with this code". */
    fun newLoginWithCode(totp: Totp)

    /** "+", Import Passwords…: the CSV the picker chose. Opens the import sheet, or an error. */
    fun importPicked(file: Path)
    /** Import on the sheet. */
    fun confirmImport()
    /** Move CSV to Trash on the sheet (deleted where there is no trash). */
    fun discardImportFile()
    fun closeImport()

    // ---- settings

    /** 1, 5 or 15. */
    fun setAutoLock(minutes: Int)
    /** Rename on [Screen.Rename]: both names typed. */
    fun renameVault(typed: String, again: String)
    /** Add device: replaces a lost device. */
    fun addDevice()
    /** Delete vault, with what was typed in the confirm field ("DELETE"). */
    fun deleteVault(confirm: String)

    // ---- everywhere

    /** Copy; [secret] (a password, a code) is cleared from the clipboard after 60 s. */
    fun copy(text: String, secret: Boolean)
    fun showHelp(h: Help)
    fun closeHelp()
    fun dismissError()
}

const val NAME_WARNING = "Do not forget this name. It is the only way into the vault and cannot be shown or recovered."
const val REPLACE_HINT = "To replace a lost computer: Add device on another of your devices, then scan its code"
const val ADD_DEVICE_LINE = "Replaces a lost device. Needs your other device and the new one, on this Wi-Fi. The lost device can no longer unlock the vault."
const val DELETE_LINE = "Your other two devices keep the vault."
const val CSV_WARNING = "The CSV holds every password in plain text."
const val TOO_LARGE = "Too large. 16 MB at most"
const val NO_PREVIEW = "No preview. Use Export"

/** The pending-saves banner and page title. */
fun pendingTitle(n: Int): String = if (n == 1) "1 saved login to review" else "$n saved logins to review"
