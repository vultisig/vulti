// What the desktop screens show and what they can ask for (docs/APP-UI.md,
// the Mac's screens; apple/Shared/UI/RootView.swift and AppModel.swift).
// DesktopModel fills UiState and implements DesktopActions; the Compose UI
// only draws the state and calls the actions.
//
// Nothing here says which vault is open: the real vault and its decoy vault
// give the same state, word for word. A vault name is in the state only while
// that vault is unlocked (Settings), never in a locked screen.
package com.vulti.desktop.core

import com.vulti.engine.trn
import com.vulti.engine.shown
import com.vulti.engine.say
import com.vulti.engine.ImportPlan
import com.vulti.engine.Kind
import com.vulti.engine.Sort
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.Totp
import java.nio.file.Path
import com.vulti.engine.tr

/** One screen of the main window. Sheets (help, import) and the error alert sit on top of it, in [UiState]. */
sealed class Screen {
    /** Until the device key and the store are ready, at start only. A spinner. */
    object Loading : Screen()

    /**
     * The locked home's unsynced changes, after their user check (docs/APP-UI.md
     * "Locked home"): what was saved here and has not joined its vault, and
     * how it syncs. [folder]: the saves for shared logins go through this
     * computer's shared folder, not a scan. Not a data class: the sites must
     * never be logged.
     */
    class Inbox(val arrived: com.vulti.engine.NewsList, val waiting: com.vulti.engine.UnsyncedList,
                /** Opened from the locked home. */
                val locked: Boolean,
                /** Saves for shared logins go through the shared folder ("<name> gets them at their next unlock"). */
                val folder: Boolean = false) : Screen() { override fun toString() = "Inbox" }

    /**
     * Locked home. Get (a site field, "Get") and its results only when the
     * state's `hasMain`; always "Unlock" and "Scan".
     * [found]: Get's logins, each with Copy; [notFound]: "None found" with Add
     * prefilled ([com.vulti.engine.fullSite] of it); [note]: one line
     * ("Saved. Joins the vault at next unlock.", "Too many tries. Wait N minutes.",
     * "Saved. <name> gets it at their next unlock.", "No longer shared").
     *
     * Sharing (docs/APP-UI.md "Sharing", "On the other person's device"):
     * while the state's `sharedBy` is set this computer is a member: one line
     * under Get and Add, "Shared by <name>" (with " · Updated <time>" once
     * `sharedUpdatedMs` is known), and a small **Leave** (confirm
     * "Remove the shared logins from this device?", then
     * [DesktopActions.leaveSharing]). While the state's `offers` is not empty
     * (no vault here, another account shared with this one), each shows
     * "<ownerName> shared logins with you" with **Use**
     * ([DesktopActions.useOffer]) and **Not now** ([DesktopActions.putOffOffer]).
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
     * device", hint "Create one with that name?", a "Vault name again"
     * field (the name is not shown; while it differs,
     * [DesktopActions.matchesTypedName] false: "Not the name you typed
     * before"), the choice **3 devices** (first, chosen) / **2 devices**
     * / **1 device** with [THREE_DEVICES_LINE] / [TWO_DEVICES_LINE] /
     * [ONE_DEVICE_LINE] under it (docs/SPEC.md 6.27),
     * the warning [NAME_WARNING], "Create vault" (enabled once it matches),
     * "Scan instead", Cancel.
     */
    object NoVault : Screen()

    /**
     * Scan: "Hold the code up to the camera", hint "The code on your other
     * device". [camera]: a camera is open and its frames come in
     * [DesktopModel.cameraFrames]; without one, or besides it, the UI offers
     * "Open picture…" ([DesktopActions.scanImage]) and "Paste"
     * ([DesktopActions.scanClipboard]). Cancel.
     *
     * [forKey]: Scan on "Check your emergency key" ([DesktopActions.scanForCheck]):
     * "Hold the key's QR up to the camera"; a key's QR goes back to the check
     * for its passphrase, anything else to the check with "That isn't this
     * vault's key". Cancel goes back to the check.
     */
    data class Scan(val camera: Boolean, val forKey: Boolean = false) : Screen()
    /** Take Photo (APP-UI.md "Photos"): the camera, a shutter and Close; [camera] false when none opened. Unlocked only. */
    data class TakePhoto(val camera: Boolean) : Screen()

    /**
     * A QR code to scan from this screen ([QrCodes.matrix] of [qr]), [title]
     * above it, [hint] under it if any, Cancel. Show share code: "Scan with
     * their device", hint "Only the first time. After that it updates on its own while both have Vulti open".
     */
    data class ShowCode(val title: String, val qr: String, val hint: String? = null,
                        /** The share code: also **Copy code**, for a device that cannot scan (docs/REMOTE-AGENT.md). */
                        val copyable: Boolean = false) : Screen()

    /**
     * A new device scanned the share code: "Share with <[name]>?" with
     * **Share** and **Don't** ([DesktopActions.answerShare]). Share: then a
     * tick, "Shared with <name>"; Don't: back where Show share code was.
     */
    data class ShareAsk(val name: String) : Screen()

    /** Working: a spinner (a tick when [done]), [title], [hint], Cancel. A blank title: the first moment of a flow. */
    data class Busy(val title: String = "", val hint: String? = null, val done: Boolean = false) : Screen()

    /** The end of a flow: a tick ([ok]) or a cross, [title], [hint], and "Done". */
    data class Result(val ok: Boolean, val title: String, val hint: String? = null) : Screen()

    /**
     * Show share code, once a phone scanned: the picture of the shared logins
     * going to it (ui/ShareGraph.kt). [progress] is where that phone has got
     * to; [end] null while it runs, else true (ticked, [title] "Shared with
     * <name>") or false (red at its step, [title] why).
     */
    data class Sharing(val progress: com.vulti.engine.ShareProgress, val end: Boolean? = null, val title: String? = null) : Screen()

    /**
     * Locked Add (under "None found", or a browser's Save while locked): Site,
     * Username, Password with Generate password ([GenStyle]), Notes, "Save"
     * ([DesktopActions.saveLocked]).
     *
     * With [edit], the locked Edit of a Get result (title "Edit"): the site
     * is shown, not editable (another site would be another login); Username,
     * Password and Notes start as the login has them and may all change;
     * "Save" is enabled once the password is not empty and something differs
     * from [username], [password], [notes]; the footer says "Approve at next
     * unlock."; [totp] is kept. [fromBrowser]: the browser waits for the
     * answer (closing the form answers "Not saved").
     */
    data class AddLocked(
        val site: String = "", val username: String = "", val password: String = "",
        val edit: Boolean = false, val totp: Totp? = null, val fromBrowser: Boolean = false,
        val notes: String = "",
        /** An Edit of a login from the shared logins: it goes to their owner. */
        val shared: Boolean = false,
    ) : Screen()

    /**
     * Locked Add of a typed item ([kind]: card, identity, wifi, note, ssh),
     * from the locked home's "+": the item form; Save
     * ([DesktopActions.saveLockedItem]) puts it in the main vault's inbox.
     */
    data class AddItemLocked(val kind: String, val preset: Map<String, String> = emptyMap()) : Screen()
    /** A member's Edit of a secure note shared with it ([id]: the note's, from Get): the note form; Save goes to the owner. */
    data class EditSharedNote(val id: String, val title: String, val text: String) : Screen()

    // ---- unlocked

    /**
     * The vault list: search, sort, kind filter, the filter pill
     * (`<vault name> | shared | decoy`, the state's `pill`), link status, "+",
     * gear, Lock. A row has a small "decoy" pill when in `decoyIds` and a
     * "shared" pill when in `sharedIds`; right-click offers Add to decoy /
     * Remove from decoy and Share / Stop sharing (disabled while `shareAll`);
     * a file offers neither.
     *
     * On the `shared` segment, above the list: **Show share code**
     * ([DesktopActions.showShareCode]) and **Shared with**: the state's
     * `members`, each [SharedRow.line] under its name; none: "Not shared with
     * anyone yet".
     */
    object VaultList : Screen()

    /**
     * An entry's detail. [note]: one line under a file's buttons ("No preview.
     * Use Export", "Not exported"). A login also has the switches "Show in
     * decoy" and "Shared" (on when in `sharedIds`; disabled while `shareAll`).
     */
    data class Detail(val id: String, val note: String? = null) : Screen()

    /**
     * The long list's site page (docs/APP-UI.md "Long lists"): the logins of
     * one site by username, each opening its own detail. Not a data class:
     * the site must never be logged.
     */
    class Site(val host: String) : Screen() {
        override fun equals(other: Any?) = other is Site && other.host.equals(host, ignoreCase = true)
        override fun hashCode() = host.lowercase().hashCode()
        override fun toString() = "Site"
    }

    /**
     * The login form. [id] null: "+" (a new login), prefilled from the
     * fields; otherwise Edit of that entry. Site, Username, Password with
     * Generate password ([GenStyle]), Notes, "Quick access" (default on), the
     * code if [totp]. [fromBrowser]: as for [AddLocked].
     */
    data class Edit(
        val id: String?, val site: String = "", val username: String = "", val password: String = "",
        val totp: Totp? = null, val fromBrowser: Boolean = false,
        /**
         * "+", Card / ID / Wi-Fi / Secure note / SSH key: a new item of this
         * kind (`Items.kinds`), with the item form. An Edit of an item has
         * [id] and takes the kind from the entry.
         */
        val kind: String? = null,
        /** An Add's first field values: a secret key's type, from "+". */
        val preset: Map<String, String> = emptyMap(),
    ) : Screen()

    /** "+", File, after the picker: Label (prefilled), name and size, Notes, "Save"; or with [tooLarge] only [TOO_LARGE]. */
    /** [locked]: dropped on the locked app; Save puts it in the inbox (an unsynced change). */
    data class AddFile(val name: String, val size: Long, val tooLarge: Boolean = false, val locked: Boolean = false) : Screen()

    /** Open: the file shown inside Vulti, from `UiState.preview`. Closing it drops the decrypted bytes. */
    /** [title]: a file shared with this account, opened from a locked Get (no entry here; [id] is its blob id). */
    data class Preview(val id: String, val title: String? = null) : Screen()

    /**
     * The pending saves: each with its site, the lines [pendingChanges] gives,
     * and Update (when it matches a login), Keep both, Discard.
     */
    object Pending : Screen()

    /**
     * Settings: **Remind me about unsynced
     * passwords** (`remindUnsynced`, [DesktopActions.setRemindUnsynced]), on
     * this computer only; this vault's name, one row per device of the vault
     * (the state's `devices`, each with "This device", "Synced <time>" or
     * "Not synced yet"), key storage; Rename vault; Add device with
     * [addDeviceLine]; Browsers (AutoFill); Sharing; Delete vault (type
     * DELETE) with [deleteLine].
     *
     * Decoy: a switch **Use retired logins as decoy** (`decoyRetired`,
     * [DesktopActions.setDecoyRetired]), "The decoy vault also shows every
     * retired login."
     *
     * Sharing: one row **Sharing**, with [sharingLine] under it ("Off" or
     * "2 people · 41 shared"), that opens [SharingPane]
     * ([DesktopActions.openSharing]).
     */
    object Settings : Screen()

    /**
     * Settings, **Sharing**: its own pane, titled "Sharing" (APP-UI.md
     * "Sharing", **Settings, Sharing**). **Show share code**, the **Shared
     * with** rows, each with **Remove** (which it confirms), and
     * **Share with a <OS> account** (`accountLabel`, `shareAccounts`, none:
     * [NO_ACCOUNTS]; only when `accountSharing`). Then **What they get**: a
     * switch **Everything** ([DesktopActions.setShareEverything]) and one row
     * per kind of `sharing.rows` with "<n> of <m> shared" or "None yet" and
     * a switch ([DesktopActions.setShareKind]); a click on the row opens
     * [SharingKind]. Under it the two lines of [SHARING_LINES]. No switch
     * for one-time codes (members never get them, SPEC.md 6.23).
     */
    object SharingPane : Screen()

    /**
     * A kind's list in the Sharing pane, titled with its plural name: every
     * entry of [kind] that can be shared, A to Z, with a switch each (the
     * entry's "Shared" switch). While the kind's switch is on they all show
     * on and disabled under [chooseOneByOne]. None: "None yet".
     */
    data class SharingKind(val kind: String, val member: String? = null) : Screen()

    /**
     * One member, from Sharing's "Shared with": "Same as everyone else" (the default), or off, its
     * own choice of what it gets ([UiState.memberSharing]), starting as a copy of the default.
     */
    data class SharingMember(val member: String) : Screen()

    /**
     * A bot on Ask first (SPEC.md 6.33), from its page's "Always available"
     * row: the logins it gets ([UiState.botLogins]), each with a switch; on,
     * that one is always available.
     */
    data class BotAlways(val member: String) : Screen()

    /** A grant running for a bot, from its page: the logins it allows, titled with its line. */
    data class GrantLogins(val member: String, val grant: String) : Screen()

    /**
     * Rename vault: "New name" and "New name again" (dots), the warning
     * [NAME_WARNING], "Rename". Errors arrive in `formError`.
     */
    object Rename : Screen()

    /** An otpauth:// link: Add code to (suggested logins, "New login with this code", all logins). */
    data class AddCode(val totp: Totp) : Screen()

    // ---- setup with two devices: the emergency key (unlocked; docs/APP-UI.md "Adding a vault")

    /**
     * "Save your emergency key": the choice **Picture** (first, chosen; the
     * warning [KEY_PICTURE_WARNING]) or **QR code** (**Passphrase** and
     * **Repeat passphrase**, dots with an eye, the warning
     * [KEY_PASSPHRASE_WARNING]); **Make key**
     * ([DesktopActions.makeEmergencyKey]; errors in `formError`) and
     * **Saved on my other device** ([DesktopActions.keySavedElsewhere]); no Not now.
     */
    object KeyForm : Screen()

    /**
     * The emergency key: "Emergency key" with [qr] drawn as a QR or the
     * [picture] the user chose with the key hidden in it (opaque RGBA,
     * [width] x [height], any shape; the warning [KEY_PICTURE_WARNING],
     * **Choose another picture**, [DesktopActions.chooseAnotherPicture]);
     * **Save to Files** (the "save as" dialog, [DesktopActions.saveKeyImage])
     * and **Check key** (no Not now; a click on the picture or QR shows it
     * alone over the whole window); without [check] (a key another device's
     * export handed over, or a three-device export), **Done**. [madeOn]: the
     * picture was made on that device and sent here (APP-PROTOCOL.md "The
     * picture on every device"): "Made on <device>" ([madeOnLine]) under the
     * title, and no Choose another picture. SECRET: memory only.
     */
    class KeyShown(val qr: String?, val picture: ByteArray?, val width: Int, val height: Int = width, val check: Boolean = true,
        /** Choose another picture is offered: the picture key is still held (it goes when the connection closes). */
        val another: Boolean = true,
        /** The picture's file, the bytes Save to Files writes: made here, those sent to the other devices; sent here, as they came. */
        val png: ByteArray? = null,
        val madeOn: String? = null) : Screen() {
        fun withoutAnother() = KeyShown(qr, picture, width, height, check, another = false, png = png, madeOn = madeOn)
    }

    /**
     * The picture was made on device [by] (docs/APP-PROTOCOL.md "The picture
     * on every device"), before one was made here: "Picture key made on
     * <by>" ([pictureMadeOn]) with **Check key** where this device's run ends
     * with the check ([check]: [DesktopActions.checkEmergencyKey]), else **Done**.
     * [receiving]: its picture may still come ([RECEIVING_PICTURE]); once it
     * comes, whole and checked, a [KeyShown] with its `madeOn` replaces this.
     */
    data class PictureMade(val by: String, val check: Boolean, val receiving: Boolean = false) : Screen()

    /**
     * The picture key, before it is shown (docs/APP-UI.md "Export emergency
     * key"): the picture it is hidden in. **Upload a picture** (an image
     * file, or one dropped on the window: [DesktopActions.hideInPicture]) or
     * one of the gallery's `emergencyGalleryCount()` pictures
     * ([DesktopActions.hideInGallery]). While [hiding] (seconds) "Hiding the
     * key in your picture"; a picture that can't hold the key leaves
     * [PICTURE_CANT_HOLD] in [error]. [check]: as for [KeyShown]. [back]:
     * Back (to the key form, or the picture shown before); else, without
     * [check], Cancel.
     */
    data class ChoosePicture(val check: Boolean = true, val back: Boolean = false, val hiding: Boolean = false, val error: String? = null) : Screen()

    /**
     * "Check your emergency key" with [CHECK_KEY_LINE]: **Choose image**
     * (or an image dropped on the window, [DesktopActions.keyImage]), **Scan**
     * ([DesktopActions.scanForCheck]), and nothing under them. [askPassphrase]: a QR was read, so its
     * **Passphrase** and **Check** ([DesktopActions.keyPassphrase]). Errors
     * ("That isn't this vault's key", "Wrong passphrase", "This picture
     * doesn't open a vault") in `formError`; a pass ends in a tick
     * "Emergency key checked" / "Keep it away from your devices." and Done.
     */
    data class CheckKey(val askPassphrase: Boolean = false, val picture: Boolean = true) : Screen()

    // ---- password health, activity, backup and export (unlocked)

    /**
     * Password health (docs/APP-UI.md "Password health"): the state's
     * `health`; one line ([healthSummary]), "Turn on the breach check in
     * Settings." while it is off, then one section per issue.
     */
    object Health : Screen()

    /** Settings, Activity: the state's `activity`, newest first; "Nothing yet"; the footer. */
    object Activity : Screen()

    /**
     * Settings, Backup and export: Include files (the state's `backupFiles`),
     * Save encrypted backup…, Restore from backup…, Export passwords as CSV…
     * (behind its warning, then "CSV saved" while `csvSaved`), the state's
     * `exportNote`, the footer, and Export emergency key.
     */
    object Backup : Screen()

    /**
     * Settings, About (and the Help menu, locked too): Docs ([topic] null:
     * the list; else that topic's page), Privacy or Terms, drawn from the
     * state's `docs` (docs/APP-UI.md "Settings", About).
     */
    data class Docs(val kind: com.vulti.engine.HelpPages.Kind, val topic: String? = null) : Screen()

    /**
     * Export emergency key (docs/APP-UI.md "Settings"): the choice and
     * warnings of [KeyForm] under "Export emergency key" and its hint, with
     * **Export** ([DesktopActions.makeEmergencyKey]) and Cancel. Then the
     * user check, the vault locks, and the other devices scan.
     */
    object ExportKey : Screen()

    /**
     * "Emergency key" (docs/APP-UI.md "Opening with the emergency key"), on
     * the locked home after Scan read a key: **Passphrase** ([passphrase]: a
     * QR; a picture has none), **Vault name**, **Open**
     * ([DesktopActions.openWithKey]), Cancel. The key itself stays in the
     * model. Not a data class, so nothing about it is ever logged.
     */
    class OpenKey(val passphrase: Boolean) : Screen() {
        override fun equals(other: Any?) = other is OpenKey && other.passphrase == passphrase
        override fun hashCode() = passphrase.hashCode()
        override fun toString() = "OpenKey"
    }

    // ---- one-device vaults (docs/SPEC.md 6.27; docs/APP-UI.md "Locked home", "Adding a vault")

    /**
     * Unlock when the main vault is a one-device vault: **Open with your
     * key** / [OPEN_WITH_KEY_LINE], **Choose your key** (an image file, or
     * one dropped on the window: [DesktopActions.chooseKey]), Cancel, and the
     * quiet **Lost your key? Use your code** (Scan, for the QR code). Then
     * [OpenKey], as for any emergency key.
     */
    object KeyOpen : Screen()

    /**
     * Opening with a key found no vault for the name here (docs/APP-UI.md
     * "Restore on a new device"): "No vault here" / [RESTORE_LINE],
     * **Choose backup** ([DesktopActions.restoreChooseBackup]) and Cancel;
     * [error]: why the last backup chosen was refused.
     */
    data class RestoreOffer(val error: String? = null) : Screen()

    /**
     * One-device setup, after both keys are checked: **Back up your vault**
     * / [KEEP_BACKUP_LINE], **Save encrypted backup…** and **Not now**
     * ([DesktopActions.backupStepDone]); then [SecondDevice].
     */
    object KeepBackup : Screen()

    /** One-device setup, last: **Add a second device** / [SECOND_DEVICE_LINE], **Add device** and **Not now**. */
    object SecondDevice : Screen()
}

/**
 * Which key screen of a one-device vault is up (docs/APP-UI.md "Adding a
 * vault", One device): the QR code, the picture key, their checks, and on
 * Restore on a new device the other key read before the restore.
 */
enum class OneStep { QR, PICTURE, CHECK_QR, CHECK_PICTURE, RESTORE_QR, RESTORE_PICTURE }

/** Settings, About: the site's pages; [help] null while loading, or with [failed]: "Couldn't load.". */
data class DocsState(val help: com.vulti.engine.HelpPages.Help? = null, val failed: Boolean = false)

/** One row of Settings, Activity: what happened ([text]), on which device, and when. */
data class ActivityRow(val id: String, val text: String, val device: String, val atMs: Long)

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
    /** "Your vault": beside the pill while the vault's name is chosen. */
    VAULT,
    /** "The decoy vault": beside the pill while `decoy` is chosen. */
    DECOY,
    /** "Sharing": beside the pill while `shared` is chosen. */
    SHARING,
    /** "Replacing a device": beside Add device. */
    REPLACING,
}

/**
 * The import sheet: [source] (the CSV's file name), the counts New
 * (`plan.entries.size`), Already in Vulti, Repeated in the file, Empty rows skipped, then the new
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

/**
 * Importing one-time codes (+ , Import Codes…): the codes gathered from
 * scanned Google transfer pictures or an export file, and once saved, how
 * many were added. Not a data class: the codes hold secrets.
 */
class CodeImportSheet(
    val gathered: com.vulti.engine.CodeImport.Gathered = com.vulti.engine.CodeImport.Gathered(),
    val imported: Int? = null,
    val error: String? = null,
) {
    override fun toString() = "CodeImportSheet"
}

/** A file opened inside Vulti, in memory only; dropped when its screen goes and at lock. */
sealed class FilePreview {
    /** PNG, JPEG, GIF, BMP, WebP bytes, for the UI to decode. */
    class Image(val bytes: ByteArray) : FilePreview()
    class Text(val text: String) : FilePreview()
    /** A PDF, its pages drawn as they scroll into view. Closed when the preview goes. */
    class Pdf(val pages: PdfPages) : FilePreview()
}

/** The agent's access, for the banner: how many logins, until when. */
data class AgentGrantLine(val logins: Int, val untilMs: Long)

/** One line in Settings, Browsers: where the browser host is registered. [note]: found but not registered, and why. */
data class BrowserRow(val name: String, val installed: Boolean, val note: String? = null)

/** The list's filter pill: `<vault name>` (everything), `shared` (what members get), `decoy`. */
enum class Pill { ALL, SHARED, DECOY }

/** A member's status: `synced` against what is shared now. */
enum class ShareStatus(private val en: String) {
    UP_TO_DATE(shown("Up to date")),
    /** It holds an older set. */
    UPDATE_WAITING(shown("Update waiting")),
    NOTHING_YET(shown("Nothing received yet"));

    val label: String get() = say(en)
}

/**
 * One "Shared with" row: [name] on the first line, [line] on the second.
 * [kind] is "Device", "Bot" or "Account here"; [lastSeenMs] 0 = never connected.
 * The same on every device of the owner (it comes from the vault).
 */
data class SharedRow(val id: String, val name: String, val kind: String, val status: ShareStatus, val lastSeenMs: Long,
                     /** It gets its own choice, not the default. */
                     val own: Boolean = false,
                     /** A bot (it joined with vulti-agent): its page has Logins, Ask first or Always available. */
                     val bot: Boolean = false,
                     /** A bot on Ask first. */
                     val askFirst: Boolean = false,
                     /** Under Ask first, the logins that stay Always available. */
                     val openIds: List<String> = emptyList()) {
    /** "Device · Own choice · Up to date · Last connected 2 h ago"; [ago] words a time ("2 h ago"). */
    fun line(ago: (Long) -> String): String =
        listOfNotNull(kind, if (own) tr("Own choice") else null, status.label,
            if (lastSeenMs == 0L) tr("Never connected") else tr("Last connected {0}", ago(lastSeenMs))).joinToString(" · ")
}

/** Settings, Sharing, Share with a <OS> account: another account here that opened Vulti and has no vault. */
data class AccountRow(val uid: Long, val name: String)

/** One of the vault's devices in Settings (three, or two): its name, and when it last synced (as it recorded in the vault). */
data class DeviceRow(val id: Int, val name: String, val syncedAtMs: Long?, val isThis: Boolean)

/**
 * Generate password's options, kept for the next form: [words] (2 to 5),
 * **Numbers** ([digits]) and **Special character** ([special]). Shown under
 * the password once Generate was used, each change making a new password;
 * with the line [strengthLine].
 */
data class GenStyle(val words: Int = 3, val digits: Boolean = true, val special: Boolean = true) {
    val style: uniffi.vulti_ffi.PasswordStyle get() = uniffi.vulti_ffi.PasswordStyle(words.coerceIn(2, 5).toUByte(), digits, special)
    /** About how many bits of strength. */
    val bits: Int get() = uniffi.vulti_ffi.passwordBits(style).toInt()
    val strengthLine: String get() = say(uniffi.vulti_ffi.passwordStrength(style)) + " " + tr("Turn off what a site does not allow; add a word to make up for it.")
}

/** Everything the window shows. Immutable; a new one comes for every change. */
/**
 * "site · username · 2FA" (SPEC.md 6.23): another device of the vault did a
 * Get for a login whose code needs two devices and sent its piece. Show code
 * joins this computer's piece with it; [code] is then the whole code, in
 * memory only. [failed]: no piece here for that login, or the other's expired.
 */
data class CodeAskState(val host: String, val username: String, val code: uniffi.vulti_ffi.Totp? = null, val failed: Boolean = false,
                        /** A card's CVV (SPEC.md 6.24): [host] is the card's title, [username] its holder. */
                        val cvv: Boolean = false,
                        /** A code field waits on the device that asked: Share (fills it there and closes) and Show code; closing declines. */
                        val back: Boolean = false,
                        /** The home whose vault the login is in: the sheet wears its colour. */
                        val home: Int = 0)

/**
 * A member asks for a shared login's code (SPEC.md 6.30): Share sends it
 * and closes; closing declines. [second]: another device of the vault
 * approved first and sent its piece. [status]: why Share did not close.
 */
data class MemberAskState(val ask: com.vulti.engine.MemberAsk, val second: Boolean = false, val status: String? = null)

/**
 * A bot asks for logins (SPEC.md 6.33): Allow (after the user check) or
 * Decline. [allowing]: the user check is open. Allowed, it closes.
 */
data class LoginAskState(val ask: com.vulti.engine.LoginAsk, val allowing: Boolean = false,
                         /** Opened by Review on a locked computer: Allow needs no second check. */
                         val locked: Boolean = false,
                         /** Locked: how many more it asks for that only an unlock gives. */
                         val needUnlock: Int = 0)

/**
 * The same on a locked computer, before the user check: that a bot asks, and
 * no more. Review opens [LoginAskState]. [needsUnlock]: nothing it asks for
 * is in quick access.
 */
data class LockedLoginAskState(val ask: com.vulti.engine.LockedLoginAsk, val checking: Boolean = false, val needsUnlock: Boolean = false)

/**
 * What the screens know of the vaults on this device. [colour]: the app's
 * colour, of the vault in front. [other]: the other vault's colour, null
 * with one vault. [otherInbox]: what waits in its Inbox. [canAdd]: (+) is
 * offered. [picking]: "Pick a colour for this vault" is up.
 */
data class HomesUi(val front: Int = 0, val colour: String = com.vulti.engine.HomeColour.GOLD, val other: String? = null, val otherInbox: Int = 0,
                   val canAdd: Boolean = false, val picking: Boolean = false, val reduceMotion: Boolean = false,
                   /** Storage unread: the locked home is replaced by the storage screen. */
                   val unread: Boolean = false,
                   /** The vault in front was saved by Add device and never opened here: its locked home offers "Remove this vault". */
                   val unopened: Boolean = false,
                   /** [unread], and the move has run to its end: "Set aside and continue" is offered. */
                   val canSetAside: Boolean = false,
                   /** The picker's "In use" colour while a second vault is being added (the first vault's); null: [other]. */
                   val inUse: String? = null) {
    /** The colour of vault [home], for a sheet or a row that is that vault's. */
    fun colourOf(home: Int): String = if (home == front || other == null) colour else other
    val two: Boolean get() = other != null
}

data class UiState(
    val screen: Screen = Screen.Loading,
    /** The vaults on this computer: the colour in front, the other one's logo, (+), the colour picker. */
    val homes: HomesUi = HomesUi(),
    /** A bot's ask for logins ([LoginAskState]); shown over any screen, after the code asks. Locked: only once reviewed. */
    val loginAsk: LoginAskState? = null,
    /** Locked, that a bot asks ([LockedLoginAskState]): over the locked home. */
    val lockedAsk: LockedLoginAskState? = null,
    /** Bots' Allows running now (no passwords): each bot's page lists its own, with End access. */
    val loginGrants: List<com.vulti.engine.RunningGrant> = emptyList(),
    /** On a bot's page and its Always available list: the logins it gets, A to Z. */
    val botLogins: List<com.vulti.engine.BotLogin> = emptyList(),
    /** A member's ask for a code ([MemberAskState]); shown over any screen, before the 2FA ask. */
    val memberAsk: MemberAskState? = null,
    /** Another device sent its piece of a code ([CodeAskState]); shown over any screen. */
    val codeAsk: CodeAskState? = null,
    /** This computer has a main vault: the locked home offers Get. */
    val hasMain: Boolean = false,
    /** Saves made while locked that have not joined their vault yet: the locked home's label. */
    val unsynced: Int = 0,
    /** Changes on the other devices this locked computer has not seen yet (SPEC.md 6.26). */
    val news: Int = 0,
    /** A vault is unlocked (the list and its screens). */
    val unlocked: Boolean = false,
    /** The unlocked vault's entries, all of them. */
    val entries: List<Entry> = emptyList(),
    /** [entries] but the files, after search, sort, kind and the decoy pill: what the Passwords side shows. */
    val visible: List<Entry> = emptyList(),
    /** Pending saves to review ([pendingTitle] for the banner). */
    val pending: List<PendingSave> = emptyList(),
    /** The unlocked vault has its first contents; false: "Waiting for your other device" under a spinner. */
    val ready: Boolean = true,
    /** The linked device's name ("Linked to <name>", green dot), or null ("Not linked", grey dot). */
    val linkedTo: String? = null,
    /** How that link goes: "local", "direct" or "relay" ("Linked to <name> (relay)"). */
    val linkedBy: String? = null,
    /** When the last delta came over the link ("Synced <time>"), 0 = never. */
    val syncedAtMs: Long = 0,
    /** The Inbox's "Connection": the sessions open now, and the devices automatic sync keeps trying. */
    val connections: List<com.vulti.engine.Connections.Peer> = emptyList(),
    val connectionsWaiting: List<com.vulti.engine.Connections.Waiting> = emptyList(),
    /** While the Inbox is open: the saves still waiting, read with no key; null on any other screen. */
    val inboxRefs: Set<String>? = null,
    /** Getting the vault's records from the linked device: the progress bar. */
    val fetching: com.vulti.engine.Fetching? = null,
    val query: String = "",
    val sort: Sort = Sort.NAME,
    /** Passwords / Files / 2FA / All (default); offered when [hasFiles]. */
    val kind: Kind = Kind.ALL,
    /** How many of the pill's entries each kind has, for the count beside each option. */
    val kindCounts: Map<Kind, Int> = emptyMap(),
    /** The vault holds a one-time code or an item: the kind filter is shown (files are on the Files side). */
    val hasFiles: Boolean = false,
    /** "Passwords | Files": the Files side, the file explorer, is open. [visible] never holds files. */
    val filesMode: Boolean = false,
    /** The folder the explorer shows ("" for the top): a file added on the Files side goes in it. */
    val fileFolder: String = "",
    /** Every folder: those files sit in, their parents, and the empty ones made on this computer. */
    val fileFolders: Set<String> = emptySet(),
    /** The filter pill's segment. Back to [Pill.ALL] at every unlock. */
    val pill: Pill = Pill.ALL,
    /** Ids of what members get now (the row's "shared" pill, the detail's switch, the `shared` segment). */
    val sharedIds: Set<String> = emptySet(),
    /**
     * Passkeys shown with their login (SPEC.md 6.13): a passkey's own entry is left out of
     * the lists, its login's row says "Passkey" and its detail "Passkey stored", with Remove passkey.
     */
    val passkeys: com.vulti.engine.PasskeyFolds = com.vulti.engine.PasskeyFolds.NONE,
    /**
     * The Sharing pane's kinds, switches and counts, and which entries can
     * be shared at all (`shareableKinds`). While an entry's kind is switched
     * on it is shared anyway and its own controls are disabled.
     */
    val sharing: com.vulti.engine.Sharing.View = com.vulti.engine.Sharing.View(emptyMap(), emptySet(), null),
    /** On a member's page and its kind lists: what that member gets. */
    val memberSharing: com.vulti.engine.Sharing.View? = null,
    /** "Shared with": the unlocked vault's members. */
    val members: List<SharedRow> = emptyList(),
    /** Other accounts here to share with (Settings, Sharing). */
    val shareAccounts: List<AccountRow> = emptyList(),
    /** This computer has a folder shared between accounts: "Share with a <OS> account" is offered. */
    val accountSharing: Boolean = false,
    /** "Windows account", "Linux account": Settings, Sharing's "Share with a …". */
    val accountLabel: String = "",
    /** Locked: this computer is a member; "Shared by <name>" and Leave on the home. Null: not a member. */
    val sharedBy: String? = null,
    /**
     * A member: when its owner's logins last came, by a scan or automatic
     * sync (ms; 0 = not known): "Shared by <name> · Updated <time>", the same
     * line whether or not anything changed.
     */
    val sharedUpdatedMs: Long = 0,
    /** Settings, "Remind me about unsynced passwords" (this computer only, not in the vault). */
    val remindUnsynced: Boolean = true,
    /** Settings, On trial: "Use iroh as well as tailcat" (this computer only); null: iroh is not in this build, so nothing is shown. */
    val irohTrial: Boolean? = null,
    /** Under that switch: this computer's count of which of the two connected first, one line each. */
    val irohLines: List<String> = emptyList(),
    /** This computer has a vault of its own (beside any shared logins): with [sharedBy], Add offers "Save to". */
    val hasOwnVault: Boolean = false,
    /** Add's "Save to" last chosen: the shared logins rather than this computer's own vault. */
    val saveToShared: Boolean = false,
    /** Locked, with no vault here: what other accounts shared with this one ("<name> shared logins with you"). */
    val offers: List<SharedFolder.Offer> = emptyList(),
    /** Settings: the vault's devices (three, or two in a two-device vault). */
    val devices: List<DeviceRow> = emptyList(),
    /**
     * The unlocked vault's emergency key was never checked (a two-device
     * setup left before its check): the list's top line [KEY_NOT_SAVED]
     * with **Export emergency key**. Never for the decoy vault.
     */
    val keyNotSaved: Boolean = false,
    /** Generate password's options. */
    val genStyle: GenStyle = GenStyle(),
    /** Ids of what the decoy shows (the row's "decoy" pill, the detail's switch): the marked logins and, with [decoyRetired], the retired ones. */
    val decoyIds: Set<String> = emptySet(),
    /** Settings, "Use retired logins as decoy": a retired login's own decoy switch and menu item are then disabled. */
    val decoyRetired: Boolean = false,
    /** Recent (docs/APP-UI.md "Long lists"): entry id to when its detail was opened on this computer, in this vault. */
    val recent: Map<String, Long> = emptyMap(),
    /** Each opened entry's last use before this open (0: none known), for the detail's "Last used". */
    val usedBefore: Map<String, Long> = emptyMap(),
    /** Blob ids on this computer: a file "On this device" can be opened and exported. */
    val held: Set<String> = emptySet(),
    /** What the Preview screen shows. */
    val preview: FilePreview? = null,
    /** The unlocked vault's name, for Settings and the pill. Null while locked. */
    val vaultName: String? = null,
    /** This computer's id in the unlocked vault. */
    val deviceId: Int? = null,
    /** What protects the device key (TPM, system keyring, file). */
    val keyStorage: String? = null,
    /** Why this computer cannot keep a device key; shown on the locked home instead of Get. Null: it can. */
    val keyProblem: String? = null,
    /** Why this computer cannot ask Windows Hello / the account password / polkit. Null: it can. */
    val userCheckProblem: String? = null,
    /** Browsers the extension host was registered with. */
    val browsers: List<BrowserRow> = emptyList(),
    /** An agent asks which logins it may change (SPEC.md 6.22): the access sheet, over any screen. */
    val agentAsk: AgentAsk? = null,
    /** The time the access sheet starts on: the one picked last time, in minutes. */
    val agentMinutes: Int = 60,
    /** The agent's access while it lasts: the list's banner, with End. */
    val agentGrant: AgentGrantLine? = null,
    /** This copy's vulti-relay, for Password health's agent prompts; null when there is none (development). */
    val agentRelay: String? = null,
    /** This computer can join a Wi-Fi item's network (Join beside Show QR). */
    val canJoinWifi: Boolean = false,
    /** Join's progress: "Joining <name>…", "Joined <name>", "Couldn't join <name>: <reason>"; cleared on every screen change. */
    val joinLine: String? = null,
    /** A Join is running: [joinLine] says so, and Join is disabled. */
    val joining: Boolean = false,
    /** Setup or Add device under way: who has joined, shown as steps above its code or progress (APP-UI.md "Joining"). */
    val join: com.vulti.engine.JoinProgress? = null,
    /** A help sheet to show, or null. */
    val help: Help? = null,
    /** The import sheet, or null. */
    val importSheet: ImportSheet? = null,
    /** The one-time-code importer (+ , Import Codes…); null when it is not open. */
    val codeImportSheet: CodeImportSheet? = null,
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
    /** A locked Get is looking up, after its user check: Get shows a spinner. */
    val getting: Boolean = false,
    /** Password health of the unlocked vault; null while locked. Memory only. */
    val health: uniffi.vulti_ffi.PasswordHealth? = null,
    /** Settings, "Check for breached passwords" (this computer only, off by default). */
    val breachCheck: Boolean = false,
    /** The breach check is on and some passwords could not be checked. */
    val breachIncomplete: Boolean = false,
    /** Settings, Activity: what happened, newest first. Only while unlocked. */
    val activity: List<ActivityRow> = emptyList(),
    /** Backup and export, Include files: how many files a backup would hold, and their bytes. */
    val backupFiles: Pair<Int, Long> = 0 to 0L,
    /** Backup and export: a backup or restore is running ("Working…"). */
    val exportBusy: Boolean = false,
    /** Backup and export: one line about the last backup, restore or CSV. */
    val exportNote: String? = null,
    /** The CSV just saved: "CSV saved" with Move CSV to Trash and Keep. */
    val csvSaved: Path? = null,
    /** Settings, About: Docs, Privacy and Terms, once one has been opened. */
    val docs: DocsState = DocsState(),
    /**
     * The vault was opened with the emergency key: no link. The bar says
     * "Opened with your key" with **Add device** in place of "Not linked".
     */
    val openedWithKey: Boolean = false,
    /** The unlocked vault is a one-device vault (SPEC.md 6.27): the lines that count devices say so. */
    val oneDevice: Boolean = false,
    /** Logins are shared with this computer, beside the vault in front: Delete vault removes them too, and says so. */
    val sharedHere: Boolean = false,
    /** Locked: the main vault is a one-device vault. Unlock opens with the key; the hint and a locked Get's codes say "key". */
    val mainOneDevice: Boolean = false,
    /** The one-device key screen that is up, or null (any other key screen, or none). */
    val oneStep: OneStep? = null,
    /** Export emergency key: the device that did not confirm the key change, for the key screens' line; null: none. */
    val keyUnconfirmed: String? = null,
    /** A picture key's devices do not all have the picture yet: the key screen has no Done or Check key ([WAITING_FOR_DEVICES]). */
    val keyWaiting: Boolean = false,
    /** A one-device vault changed since its last backup, 7 days old or more (or none): the list's top line. */
    val backupDue: Boolean = false,
    /** When the open vault's last backup was saved (unix seconds); null: none. */
    val lastBackupAt: Long? = null,
    /** A one-device vault's automatic backup: the folder it goes to; null: it is off. */
    val autoBackupFolder: String? = null,
    /** The last automatic backup was not written ([AUTO_BACKUP_FAILED]). */
    val autoBackupFailed: Boolean = false,
    /** "Make an emergency key" offers the picture: this computer holds a picture key for it (not after Add device to a one-device vault). */
    val keyPictureOffered: Boolean = true,
) {
    /** The unlocked vault has two devices (and an emergency key): the lines that count devices say so. */
    val twoDevices: Boolean get() = devices.size == 2
}

/** What the screens can ask for. Every call returns at once; the answer comes as new state. */
interface DesktopActions {
    /** Back (Escape, a back arrow): one step back; from a flow, the same as Cancel. */
    fun back()
    /** Cancel on a flow, Done on a result: back to the locked home or the list. */
    fun done()
    /** Any key or mouse input in the window: restarts the auto-lock idle time. */
    fun touch()

    // ---- two vaults on this computer (docs/APP-UI.md "Homes")

    /** A click on the other vault's logo: it comes to the front; an open vault locks first. */
    fun switchHome() {}
    /** Storage unread, Try again: the move into homes is run again. */
    fun retryStorage() {}
    /** Storage unread, "Set aside and continue": what the move left is renamed out of the way, kept. */
    fun setStorageAside() {}
    /** "Remove this vault" ([HomesUi.unopened]), confirmed. */
    fun removeUnopened() {}
    /** (+), "Add another vault": Add vault ([scan] false) or Scan, in a second home kept only when a vault is saved in it. */
    fun addAnotherVault(scan: Boolean) {}
    /** A colour for the vault in front (one of the eight); refused when the other vault has it. */
    fun setColour(colour: String) {}
    /** Done on "Pick a colour for this vault". */
    fun colourPicked() {}

    // ---- locked home, unlock, scan

    /** Unlock: the "Vault name" screen. */
    fun startUnlock()
    /** The vault name typed on [Screen.VaultName]; then the user check and the unlock code, whatever was typed. */
    fun unlock(typed: String)
    /** On [Screen.NoVault]: [again] is the name typed before (normalized); enables Create vault. */
    fun matchesTypedName(again: String): Boolean
    /**
     * Create vault on [Screen.NoVault], with the name typed again; [twoDevices]: this computer and one phone (the default);
     * [oneDevice]: this computer alone, with a QR code and a picture key (SPEC.md 6.27).
     */
    fun createVault(again: String, twoDevices: Boolean = true, oneDevice: Boolean = false)
    /** Scan (locked home, or "Scan instead"). */
    fun startScan()
    /** A code was read (camera, picture, clipboard): text as in the QR. */
    fun scanned(text: String)
    /** "Open picture…" on the Scan screen: a picture holding a code. */
    fun scanImage(file: Path)
    /** "Paste" on the Scan screen: a code's text, or a picture, on the clipboard. */
    fun scanClipboard()

    /**
     * Get on the locked home: the user check, then one lookup. [decoy]: a
     * hold of Get, which searches what the decoy vault shows.
     */
    fun get(site: String, decoy: Boolean = false)
    /**
     * The Inbox tray (locked home, vault list): one user check ("Open your
     * Inbox") when there is a list to open, none to see only who is connected.
     */
    fun openInbox() {}
    /** Add under "None found", prefilled with [site]. */
    fun openAddLocked(site: String)
    /** Edit on a Get result: a new username, password or notes for it, held for approval at the next unlock. */
    fun editLocked(login: FoundLogin)
    /**
     * Save on [Screen.AddLocked]: into the main vault's inbox and this
     * computer's quick store; a locked Edit names the login by its username
     * before. Into the shared logins (Add's [toShared] "Save to", an Edit
     * of a shared login, or no vault of its own) it goes to their owner.
     */
    fun saveLocked(site: String, username: String, password: String, notes: String = "", toShared: Boolean? = null, loginPage: String = "")
    /** "Save to" on an Add with two vaults on this computer: the next save of this form goes to vault [home]. */
    /** The locked home's "+", Card / ID / Wi-Fi / Secure note / SSH key: the item form, locked ([Screen.AddItemLocked]). */
    fun openAddItemLocked(kind: String, preset: Map<String, String> = emptyMap())
    /**
     * Save on [Screen.AddItemLocked]: one user check, then into the main vault's inbox (an unsynced change).
     * [photos]: a card's or ID's (cleaned JPEGs), each a photo file entry in "Scans" that joins the vault with it.
     */
    fun saveLockedItem(kind: String, title: String, fields: Map<String, String>, notes: String, photos: List<ByteArray> = emptyList())
    /** Edit on a secure note someone shared with this computer (SPEC.md 6.11): [Screen.EditSharedNote]. */
    fun editSharedNote(note: FoundLogin) {}
    /** Save on [Screen.EditSharedNote]: one user check, then sealed for the owner, who reviews it. */
    fun saveSharedNote(title: String, text: String) {}

    // ---- sharing, on the other person's computer

    /** Use on an offer: the user check, then the package is opened and this account becomes a member. */
    fun useOffer(offer: SharedFolder.Offer)
    /** Not now on an offer: not shown again until the app starts again. */
    fun putOffOffer(offer: SharedFolder.Offer)
    /** Leave (confirmed): the shared logins go from this computer. */
    fun leaveSharing()
    /**
     * The window came to the front. Unlocked: take in what other accounts
     * saved, and what they took. Locked: look at the shared folder again.
     */
    fun cameToFront()

    // ---- unlocked

    fun openDetail(id: String)
    /** A site row of the long list: the site page with its logins. */
    fun openSitePage(host: String)
    /** [id] null: the "+" Login form. */
    fun openEdit(id: String?)
    fun openPending()
    fun openSettings()
    fun openRename()
    /**
     * Save on [Screen.Edit]. [loginPage]: the Login page field; only what
     * `normalizeLoginUrl` keeps is stored (blank removes it).
     * [label]: the form's label ("" for none); null keeps the login's own.
     */
    fun saveEntry(id: String?, site: String, username: String, password: String, notes: String, quick: Boolean, totp: Totp?,
                  loginPage: String = "", secondFactor: uniffi.vulti_ffi.SecondFactor? = null, label: String? = null,
                  altSites: String? = null)
    /** The detail's use card (SPEC.md 6.28): counts, months, and "Used N times · mostly on …". */
    fun usageOf(id: String): Pair<uniffi.vulti_ffi.EntryUsage, String?>? = null
    /** Retire (true) or Restore (false) a login (SPEC.md 6.28). */
    fun setRetired(id: String, retired: Boolean) {}
    /** The detail's Label menu: login [id] gets [label] (`loginLabels`, "" for none), saved at once. */
    fun setLabel(id: String, label: String) {}
    /** "+", Card / ID / Wi-Fi / Secure note / SSH key: the item form for [kind]. */
    fun openAddItem(kind: String, preset: Map<String, String> = emptyMap())
    /** Save on an item's form: [id] null adds an item of [kind]; otherwise Edit (unknown fields are kept). */
    fun saveItem(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String)
    /** A note's page (APP-UI.md "Notes"): adds or edits the note and stays on the page; [saved] gets its id. */
    fun saveNote(id: String?, title: String, text: String, saved: (String) -> Unit) {}
    /** Deletes these entries and stays where it is (an emptied note, pictures it no longer shows). */
    fun deleteQuietly(ids: List<String>) {}
    /** A note's picture, opened in memory; null when it is not on this device. */
    fun notePicture(id: String, done: (ByteArray?) -> Unit) { done(null) }
    /** A picture picked for a note: only its pixels kept, sealed in Note pictures; [done] gets its file entry's id. */
    fun addNotePicture(file: java.nio.file.Path, done: (String) -> Unit) {}
    /**
     * Save on a card's or ID's form, with its photos: [kept], the entry ids of
     * the photos it had and still has; [added], the new ones (cleaned JPEGs),
     * each saved first as a photo file entry in "Scans". A photo it had and
     * no longer keeps is deleted.
     */
    fun saveItemPhotos(id: String?, kind: String, title: String, fields: Map<String, String>, notes: String,
                       kept: List<String>, added: List<ByteArray>) = saveItem(id, kind, title, fields, notes)
    /** A file entry's bytes, for a photo's thumbnail or a file's preview; [done] gets null when it is not on this computer. */
    fun photoBytes(id: String, done: (ByteArray?) -> Unit) { done(null) }
    /** Open site, Change password on site: [url] (`openSiteUrl`) in the default browser. */
    fun openSite(url: String)

    // ---- password health, activity, backup and export

    /** The list's "Password health" row. */
    fun openHealth()
    /** Settings, "Check for breached passwords". */
    fun setBreachCheck(on: Boolean)
    /** Health's Try again, when the breach check is incomplete. */
    fun retryBreachCheck()
    /** Settings, Activity. */
    fun openActivity()
    /**
     * Settings, About (or the Help menu): Docs, Privacy or Terms, or one of the
     * docs ([topic]); locked too. The last copy at once, a newer one in the background.
     */
    fun openDocs(kind: com.vulti.engine.HelpPages.Kind, topic: String? = null)
    /** Try again on "Couldn't load.". */
    fun reloadDocs()
    /** Settings, Backup and export. */
    fun openBackup()
    /** Save encrypted backup…: the backup streamed into [target], which the "save as" dialog chose. */
    fun saveBackup(target: Path, withFiles: Boolean)
    /** Restore from backup…: the file the picker chose. */
    fun restoreBackup(file: Path)
    /** Export passwords as CSV… (after its warning): the CSV to [target]. */
    fun exportCsv(target: Path)
    /** "CSV saved": Move CSV to Trash ([delete]) or Keep. */
    fun doneWithCsv(delete: Boolean)
    /** Backup and export, Export emergency key: its form. */
    fun openExportKey()
    /**
     * Open on [Screen.OpenKey]: the key's [passphrase] (a QR) is checked
     * first ("Wrong passphrase"), then "Open <vault>?", then the vault opens
     * here alone, with no link.
     */
    fun openWithKey(passphrase: String, vaultName: String)
    /** "+", File: the file the picker chose. Then the form, or "Too large. 16 MB at most". Locked: the locked file form. */
    fun filePicked(file: Path)
    /** Files dropped on the window. One: as [filePicked]. Several: each saved as its own file. Locked: kept until the next unlock. */
    fun filesDropped(files: List<Path>)
    /** Save on [Screen.AddFile] ([id] null: the picked file) or on a file's Edit (label and notes only). */
    fun saveFile(id: String?, label: String, notes: String)
    /** Open a file: images and text inside Vulti, anything else "No preview. Use Export". */
    fun openFile(id: String)
    /** Export: writes the decrypted file to [target], which the "save as" dialog chose. */
    fun exportFile(id: String, target: Path)
    /** A file shared with this account, found by a locked Get: the file itself is here, so Open and Save… work. */
    fun sharedFileHere(ref: uniffi.vulti_ffi.FileRef): Boolean
    /** Open on a shared file: shown inside Vulti, with no unlock. */
    fun openSharedFile(ref: uniffi.vulti_ffi.FileRef)
    /** Save… on a shared file: decrypted, to where the user chose. */
    fun exportSharedFile(ref: uniffi.vulti_ffi.FileRef, target: Path)
    /** Delete (after the UI's confirm). */
    fun delete(id: String)
    fun resolve(p: PendingSave, r: SaveResolution)
    /** Lock. If the quick store missed changes, one user check updates it first. */
    fun lock()

    fun setQuery(q: String)
    fun setSort(s: Sort)
    fun setKind(k: Kind)
    /** The filter pill's segment. */
    fun setPill(p: Pill)
    /** "Passwords | Files": the Files side (true), the file explorer. */
    fun setFilesMode(on: Boolean)
    /** The explorer opens folder [path] ("" for the top). */
    fun openFolder(path: String)
    /** New Folder: [path] (already checked with FileTree.named) as an empty folder. */
    fun newFolder(path: String)
    /** Rename: folder [from] becomes [to], with what is inside it. */
    fun renameFolder(from: String, to: String)
    /** Delete (after its confirmation): what folder [path] holds moves up one level; no file is deleted. */
    fun deleteFolder(path: String)
    /** Move to: file [id] into [folder] ("" for the top). */
    fun moveFile(id: String, folder: String)
    /** Add to decoy / Remove from decoy, "Show in decoy". Never for a file. */
    fun setInDecoy(id: String, on: Boolean)
    /** Settings, Decoy: "Use retired logins as decoy". Saved in the vault, so it syncs. */
    fun setDecoyRetired(on: Boolean)

    // ---- sharing, the owner (unlocked; the decoy vault has all of it, on its own state)

    /** Share / Stop sharing, the "Shared" switch, of any entry that can be shared. No confirmation. Not while its kind is switched on. */
    fun setShared(id: String, on: Boolean)
    /** A kind's switch in the Sharing pane ("login": Logins). */
    fun setShareKind(kind: String, on: Boolean)
    /** The pane's Everything switch. */
    fun setShareEverything(on: Boolean)
    /** Settings, Sharing: its pane; and a kind's list in it. */
    fun openSharing()
    fun openSharingKind(kind: String)
    /** "Shared with", a member's row: its page; there, a kind's row: that kind's list in its own choice. */
    fun openSharingMember(member: String) {}
    fun openMemberKind(member: String, kind: String) {}
    /** A member's page: "Same as everyone else" ([same]), or its own choice. */
    fun setOwnChoice(member: String, same: Boolean) {}
    /** A member's page: a kind's switch (null [kind]: Everything), in its own choice. */
    fun setMemberShareKind(member: String, kind: String?, on: Boolean) {}
    /** A member's kind list: an entry's switch, in its own choice. */
    fun setMemberShared(member: String, id: String, on: Boolean) {}
    /** Remove (confirmed) a member: a phone, or an account here (its package goes and it is told). */
    fun removeMember(id: String)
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
    /** The ask set aside on this device, unanswered. */
    fun closeLoginAsk() {}
    /** On a locked computer, Review: one user check, then who asks and for what. */
    fun reviewLoginAsk() {}
    /** Share with an account here: it becomes a member and gets its package. */
    fun shareWithAccount(uid: Long)
    /** Show share code: the share QR; a new phone is asked about ([Screen.ShareAsk]), a member updates without a question. */
    fun showShareCode()
    /** A click on the link status: the open vault shows its unlock code again, for another device to open too. */
    fun showLinkCode()
    /** Share (true) or Don't (false) on [Screen.ShareAsk]. */
    fun answerShare(share: Boolean)

    // ---- generate password

    /** A new password in the state's `genStyle`, for the form's Password field (shown, not masked). */
    fun generatePassword(): String
    /** Generate's options changed (kept for the next form); then generate again. */
    fun setGenStyle(style: GenStyle)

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

    /** "+", Import Codes…: open the code importer (empty). */
    fun beginCodeImport() {}
    /** An authenticator app's export file the picker chose (Aegis, 2FAS, otpauth list). */
    fun pickCodeExport(file: Path) {}
    /** A picture of a Google Authenticator transfer code; add it to the ones gathered. */
    fun addCodePicture(file: Path) {}
    /** Import the gathered codes; [choice] places a code the user picked by hand (index -> a login id, or "" for a new login). */
    fun confirmCodeImport(choice: Map<Int, String>) {}
    fun closeCodeImport() {}

    // ---- setup with two devices: the emergency key

    /**
     * Make key on [Screen.KeyForm]: a [picture], or a QR under [passphrase]
     * typed twice ([again]). Export on [Screen.ExportKey]: the same choice,
     * then the user check and the export run this computer hosts.
     */
    fun makeEmergencyKey(picture: Boolean, passphrase: String = "", again: String = "")
    /** Saved on my other device on [Screen.KeyForm]: clears this computer's "key not checked" flag, then the resting screen. */
    fun keySavedElsewhere()
    /** Choose another picture on [Screen.KeyShown]: the same key, back to [Screen.ChoosePicture]. */
    fun chooseAnotherPicture()
    /** Upload a picture (or a drop) on [Screen.ChoosePicture]: the key hidden in the image [file]. */
    fun hideInPicture(file: Path)
    /** A gallery picture on [Screen.ChoosePicture]: the key hidden in picture [index]. */
    fun hideInGallery(index: Int)
    /** Save to Files on [Screen.KeyShown]: a PNG (no metadata) to [target], which the "save as" dialog chose. */
    fun saveKeyImage(target: Path)
    /** Check key on [Screen.KeyShown], or on [Screen.PictureMade] with its check. */
    fun checkEmergencyKey()
    /** Scan on [Screen.CheckKey]: the camera (or a picture, or the clipboard) for the key's QR. */
    fun scanForCheck()
    /** Choose image (or a drop) on [Screen.CheckKey]: the key picture or an image of the key's QR. */
    fun keyImage(file: Path)
    /** The passphrase of the QR read on [Screen.CheckKey]. */
    fun keyPassphrase(passphrase: String)

    // ---- one-device vaults (SPEC.md 6.27)

    /** Next on a one-device vault's key: the QR code, then the picture key, then their checks. */
    fun nextKey() {}
    /** Choose your key (or a drop) on [Screen.KeyOpen]: the picture key, or an image of the QR code, read from [file]. */
    fun chooseKey(file: Path) {}
    /** Choose backup on [Screen.RestoreOffer]: the backup [file], then the other key. */
    fun restoreChooseBackup(file: Path) {}
    /** Not now on [Screen.KeepBackup] (or a backup saved there): [Screen.SecondDevice]. */
    fun backupStepDone() {}
    /** Not now on the list's backup line: hidden until the next unlock. */
    fun backupNotNow() {}
    /**
     * Back up automatically…, or Change backup folder… (one-device vault): the backup goes to
     * [folder] after every change, under a new file name, and the first is written at once.
     * On [Screen.KeepBackup] that first backup goes on to [Screen.SecondDevice].
     */
    fun autoBackupTo(folder: Path) {}
    /** Stop automatic backup. The backup file stays. */
    fun stopAutoBackup() {}
    /** Backup and export, Make a new code and key (one-device vault): the approval, then the key screens. */
    fun makeNewKeys() {}

    // ---- settings

    /** Settings, "Remind me about unsynced passwords": the daily reminder on this computer. */
    fun setRemindUnsynced(on: Boolean)
    /** Settings, On trial: "Use iroh as well as tailcat"; it takes effect when the app next starts. */
    fun setIrohTrial(on: Boolean) {}
    /** Rename on [Screen.Rename]: both names typed. */
    fun renameVault(typed: String, again: String)
    /** Add device: replaces a lost device. */
    fun addDevice()
    /** Delete vault, with what was typed in the confirm field ("DELETE"). */
    fun deleteVault(confirm: String)

    // ---- everywhere

    /** Copy; [secret] (a password, a code) is cleared from the clipboard after 60 s. */
    fun copy(text: String, secret: Boolean)
    /** The access sheet's Allow: these logins, for this many minutes. */
    fun answerAgent(ids: Set<String>, minutes: Int) {}
    /** The access sheet's Don't Allow (or closing it). */
    fun declineAgent() {}
    /** The banner's End: the agent's access ends now; open rotations stay pending saves. */
    fun endAgent() {}
    /** Join on a Wi-Fi item: adds the network to this computer and connects. */
    fun joinWifi(ssid: String, password: String) {}
    /** Take Photo from the + menu: the camera screen. */
    fun startPhoto() {}
    /** The shutter: the camera's current frame, as a photo, to the file form. */
    fun takePhoto() {}
    /** Send code…: the share code as text in a new email, for whoever can't scan (an agent on its own server). */
    fun sendCode(code: String) {}
    /** Something copied from a locked Get's login: it moves up in the next Get's results (after the next unlock). */
    fun usedLogin(site: String, username: String) {}
    fun showHelp(h: Help)
    fun closeHelp()
    fun dismissError()
    /** The 2FA ask's Show code: one user check, then the code from both pieces. */
    fun showCode()
    /** The code of [piece], once shown on the other device for this Get (SPEC.md 6.23). */
    fun shownThere(piece: uniffi.vulti_ffi.Totp): com.vulti.engine.ShownThere? = null
    /** Share, on a 2FA ask whose code field waits on the other device. */
    fun shareCode()
    /** The 2FA ask's Done. */
    fun dismissCode()
    /** Deny, on a 2FA ask whose code field waits on the other device: it hears there is no code. */
    fun denyCode()
    /** A member's ask (SPEC.md 6.30): Send code, after this computer's user check. */
    fun sendAskCode() {}
    fun declineAsk() {}
    /** Done, after Send code. */
    fun dismissMemberAsk() {}
    /** A member: ask the owner's devices for this login's code; its id, or null. */
    fun askOwnerCode(host: String, username: String): String? = null
    /** A member's ask and its answer now. */
    fun myAsk(id: String): com.vulti.engine.MyAsk? = null
}

val TWO_DEVICES_LINE: String get() = tr("Plus an emergency key, if a device is lost")
val ONE_DEVICE_LINE: String get() = tr("Use the code or the key each time you open the vault")
val OPEN_WITH_KEY_LINE: String get() = tr("Choose the picture key you saved, or drop it here")
val RESTORE_LINE: String get() = tr("Restore it from a backup and your other key")
val ONE_QR_LINE: String get() = tr("You'll scan it each time you open the vault")
val ONE_QR_WARNING: String get() = tr("With its passphrase and this device, this opens the vault. Print it, or keep it on another screen. Not on this device.")
val ONE_PICTURE_LINE: String get() = tr("Your spare, for when the QR code is lost")
val ONE_PICTURE_WARNING: String get() = tr("With this device, this picture opens the vault, with no passphrase. Keep it off this device, somewhere other than the QR code.")
val KEEP_BACKUP_LINE: String get() = tr("Your keys open the vault but hold none of it. If this device is lost, only a backup brings your passwords back.")
val SECOND_DEVICE_LINE: String get() = tr("With a second device, losing one isn't the end, and you won't need a key to open the vault.")
val BACKUP_DUE: String get() = tr("Back up your vault. Your keys don't hold your passwords; a backup does.")
val NO_BACKUP_YET: String get() = tr("No backup yet. Your keys don't hold your passwords; a backup does.")
val OPEN_WITH_KEY_TO_SEE: String get() = tr("Open the vault with your key to see it")
val NEW_KEYS_LINE: String get() = tr("For when the code or key is lost. Both are replaced.")
val ADD_DEVICE_LINE_ONE: String get() = tr("Adds a second device. Needs only the new one. Your code and key stop working.")
val DELETE_LINE_ONE: String get() = tr("This is the vault's only device. Only a backup and the code and the key bring it back.")
val BACKUP_FOOTER_ONE: String get() = tr("A backup is encrypted. It opens only in this vault, unlocked with this device and a key, or on a new device with the code and the key. Restoring adds what is missing and never undoes a newer change.")
/** The title of a one-device check screen ([OneStep]), else "Check your emergency key" for a [picture], "… code" for a QR. */
fun checkTitle(step: OneStep?, picture: Boolean) = when (step) {
    OneStep.CHECK_QR -> tr("Check your QR code")
    OneStep.CHECK_PICTURE -> tr("Check your picture key")
    OneStep.RESTORE_QR -> tr("Your QR code")
    OneStep.RESTORE_PICTURE -> tr("Your picture key")
    else -> if (picture) tr("Check your emergency key") else tr("Check your emergency code")
}
/** Backup and export, one-device vault: "Last backup <date>" or "No backup yet". [withTime]: automatic backup is on, so the time too. */
fun lastBackupLine(at: Long?, withTime: Boolean = false) = if (at == null) tr("No backup yet")
    else tr("Last backup {0}", (if (withTime) java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        else java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)).format(java.util.Date(at * 1000)))
/** Backup and export, automatic backup on: where it goes ([folder]: the folder's path). */
fun autoBackupLine(folder: String): String {
    val name = try { java.nio.file.Path.of(folder).fileName?.toString() } catch (e: Exception) { null } ?: folder
    return tr("Backs up to “{0}” after every change, replacing the last backup.", name)
}
val AUTO_BACKUP_FAILED: String get() = tr("Automatic backup failed. Choose the folder again.")
val THREE_DEVICES_LINE: String get() = tr("Recommended. Any two of them open the vault")
/** In place of Done or Check key until every device has the picture. */
val WAITING_FOR_DEVICES: String get() = tr("Waiting for every device to get this picture")
/** Under the picture when more than one device took part: one picture, the same everywhere. */
val SAME_KEY_WARNING: String get() = tr("Do not proceed unless all devices have the same key displayed here")
val KEY_PICTURE_WARNING: String get() = tr("With one of your devices, this picture opens the vault. Keep it off your devices.")
val KEY_PASSPHRASE_WARNING: String get() = tr("You'll need this passphrase to use the code. It can't be recovered.")
val KEY_QR_WARNING: String get() = tr("With its passphrase and one of your devices, this opens the vault. Keep it off your devices.")
val KEY_FORM_LINE: String get() = tr("If you lose a device, it gets you back in")
val PICTURE_CANT_HOLD: String get() = tr("This picture can't hold the key. Try another, or pick one below")
val PICTURE_NOT_AN_IMAGE: String get() = tr("That file isn't a picture")
val HIDING_PICTURE: String get() = tr("Hiding the key in your picture")
val CHOOSE_PICTURE_LINE: String get() = tr("Choose a picture to hide it in")
val CHECK_PICTURE_LINE: String get() = tr("Choose or drop the picture you saved")
val CHECK_QR_LINE: String get() = tr("Scan the QR you saved, or choose its image")
val NO_PICTURE_MADE: String get() = tr("No picture was made here")
/** "Picture key made on <device>" (docs/APP-UI.md). */
fun pictureMadeOn(device: String) = tr("Picture key made on {0}", device)
/** Under [pictureMadeOn] while the picture may still come from that device. */
val RECEIVING_PICTURE: String get() = tr("Receiving the picture")
/** Under "Your emergency key" on a picture another device made and sent here. */
fun madeOnLine(device: String) = tr("Made on {0}", device)
/** The tick's line when the check passed on another device. */
fun checkedOn(device: String) = tr("Checked on {0}", device)
/**
 * Under [NO_PICTURE_MADE]: where to make it now. [hostName] the export's
 * host; null in setup ("your other device").
 */
fun makeItOn(hostName: String?) =
    if (hostName == null) tr("Make it on your other device") else tr("Make it on {0}, or export the emergency key again", hostName)
val NAMES_DIFFER: String get() = tr("Names don't match")
val NEW_NAME_WARNING: String get() = tr("This name can't be recovered")
val KEY_NOT_SAVED: String get() = tr("Your emergency key is not saved. With two devices it is the only way back if one is lost.")
val NAME_WARNING: String get() = tr("Don't forget this name. It can't be recovered.")
val ADD_DEVICE_LINE: String get() = tr("Replaces a lost device. Needs your other device and the new one. The lost device can no longer unlock the vault.")
val ADD_DEVICE_LINE_TWO: String get() = tr("Adds a third device. Needs your other device and the new one. Your emergency key stops working.")
val DELETE_LINE: String get() = tr("Your other two devices keep the vault.")
val DELETE_LINE_TWO: String get() = tr("Your other device keeps the vault.")
/** Delete on a file or an item (confirm). */
val DELETES_EVERYWHERE: String get() = tr("Deletes it from all your devices")
val DELETES_WITH_PHOTOS: String get() = tr("Deletes it and its photos from all your devices")
/** A card's or ID's `photos` field (core `item::PHOTOS`): the entry ids of its photo file entries. No form shows it. */
const val PHOTOS = "photos"
/** The folder a card's or ID's photos are saved in. */
const val SCANS = "Scans"
/** The most photos a card or ID keeps. */
const val MAX_ITEM_PHOTOS = 4

/** Settings, Add device: [ADD_DEVICE_LINE], or in a two-device vault [ADD_DEVICE_LINE_TWO]. */
fun addDeviceLine(twoDevices: Boolean, oneDevice: Boolean = false) = if (oneDevice) ADD_DEVICE_LINE_ONE else if (twoDevices) ADD_DEVICE_LINE_TWO else ADD_DEVICE_LINE
/** Delete vault: [DELETE_LINE], or in a two-device vault [DELETE_LINE_TWO]. */
/** [otherVault]: two vaults on this computer; the other one is not touched. */
/** [sharedHere]: logins shared with this computer are kept beside the vault, and go with it. */
fun deleteLine(twoDevices: Boolean, oneDevice: Boolean = false, otherVault: Boolean = false, sharedHere: Boolean = false) =
    (if (oneDevice) DELETE_LINE_ONE else if (twoDevices) DELETE_LINE_TWO else DELETE_LINE) +
        (if (sharedHere) " ${com.vulti.engine.SHARED_GO_TOO}" else "") + if (otherVault) " " + tr("Your other vault on this device stays.") else ""
/** Rename vault's hint: who has to scan. */
/** [oneDevice]: none (it renames here alone). */
fun renameHint(twoDevices: Boolean, oneDevice: Boolean = false) = if (oneDevice) null else if (twoDevices) tr("Needs your other device") else tr("Needs both other devices")
val CSV_WARNING: String get() = tr("The CSV holds every password in plain text.")

/** Backup and export, Export emergency key: the line under it. */
fun exportKeyLine(twoDevices: Boolean) = if (twoDevices) tr("For when one of your devices is lost. Needs both devices.")
    else tr("For when two of your devices are lost. Needs all three devices.")
/** The Export emergency key form's hint. */
fun exportKeyHint(twoDevices: Boolean) = if (twoDevices) tr("Replaces the current key. Needs both devices")
    else tr("Replaces the current key. Needs all three devices")
val BACKUP_FOOTER: String get() = tr("A backup is encrypted. It opens only in this vault, unlocked with two of your devices. Restoring adds what is missing and never undoes a newer change.")
val CSV_CONFIRM_TITLE: String get() = tr("Export every password in plain text?")
val CSV_CONFIRM_TEXT: String get() = tr("The CSV is not encrypted: anyone who gets the file can read every password in it. Delete it as soon as the other app has imported it.")
/** "CSV saved": what it says about [name]. */
fun csvSavedLine(name: String) = tr("{0} holds every password in plain text. Delete it as soon as the other app has imported it.", name)
val ACTIVITY_LINE: String get() = tr("Unlocks, Gets and changes, on each device")
/** The Activity page's footer. */
fun activityFooter(max: Int) = tr("The last {0} events. Something you did not do here may mean someone else has one of your devices.", max)
val OPENED_WITH_KEY: String get() = tr("Opened with your key")
val STALE_KEY: String get() = tr("This key no longer opens the vault")
/** Scan with a camera, after four seconds with no code (a picture key cannot be read through the camera). */
val PICTURE_KEY_HINT: String get() = tr("An emergency key picture can't be scanned. Choose the image instead.")
val TOO_LARGE: String get() = tr("Too large. 16 MB at most")
val NO_PREVIEW: String get() = tr("No preview. Use Export")

/** Send code…: a mailto: address with the share code as the body (spaces as %20, as mail apps expect). */
fun sendCodeMail(code: String): String {
    fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
    return "mailto:?subject=${enc(tr("Vulti share code"))}&body=${enc(code)}"
}

/** A scanned share code of this device's own vault (APP-PROTOCOL.md "The package"). */
val OWN_VAULT: String get() = tr("This is your own vault")
/** The two quiet lines under the Sharing pane's "What they get". */
val SHARING_LINES: List<String> get() = listOf(
    tr("Cards go without their CVV and PIN, and SSH keys without the private key. One-time codes stay with you. Photos on a card or ID are not shared."),
    tr("They can look up, update and add to logins and notes, and only look at the rest. They can't unlock or see anything else."),
)

/** Under the Settings row **Sharing**: "Off" while nobody is shared with, else "2 people · 41 shared" ("1 person"). */
fun sharingLine(people: Int, shared: Int): String =
    if (people == 0) tr("Off") else trn(people, "{0} people · {1} shared", shared)

/** In a kind's list while its switch is on: "Turn off Logins to choose one by one". */
fun chooseOneByOne(plural: String) = tr("Turn off {0} to choose one by one", plural)

/** A shared file whose blob has not arrived. */
fun sharedFileWaiting(owner: String) = if (owner.isEmpty()) tr("Not on this device yet. It arrives when the owner has Vulti open")
    else tr("Not on this device yet. It arrives when {0} has Vulti open", owner)
val NO_ACCOUNTS: String get() = tr("No other account on this device has opened Vulti")
val NOT_SHARED_YET: String get() = tr("Not shared with anyone yet")
val LEAVE_CONFIRM: String get() = tr("Remove the shared logins from this device?")


/**
 * What a held save would change, against the login it matches: the
 * password ([pendingPasswordLine]), and for a locked Edit (`editOf`) "old →
 * new" for a username, the notes and another two-factor; no match, just its
 * username.
 */
fun pendingChanges(p: PendingSave, entries: List<Entry>): List<String> {
    // A member's Edit of a shared secure note (SPEC.md 6.11): its new title and text.
    p.item?.let { item ->
        val current = entries.firstOrNull { it.id == p.matches.firstOrNull() }
        val sets = p.changes.toSet()
        val lines = mutableListOf(tr("Shared note edited"))
        if ("title" in sets && current?.item?.title != item.title) lines += if (item.title.isEmpty()) tr("Title: (none)") else tr("Title: {0}", item.title)
        if ("notes" in sets && current?.notes != p.notes) lines += if (p.notes.isBlank()) tr("Text removed") else tr("Text: {0}", p.notes)
        return lines
    }
    // A member agent's Retire (SPEC.md 6.28).
    if (p.retire) return listOf(p.username, tr("Asked to retire: no longer used"))
    val current = entries.firstOrNull { it.id == p.matches.firstOrNull() } ?: return listOf(p.username)
    val edit = p.editOf != null
    // Only what Update sets (`changes`): the login keeps the rest.
    val sets = p.changes.toSet()
    val lines = mutableListOf(if (!edit || "username" !in sets || current.username == p.username) current.username.ifEmpty { p.username }
        else "${current.username} → ${p.username}")
    pendingPasswordLine(uniffi.vulti_ffi.pendingPassword(p, current))?.let { lines += it }
    if (edit && "notes" in sets && current.notes != p.notes) lines += if (p.notes.isEmpty()) tr("Notes removed") else tr("Notes: {0}", p.notes)
    if (edit && "note_line" in sets) lines += tr("Note added: {0}", p.noteLine)
    if (edit && "totp" in sets) lines += if (current.totp != null || current.ownerCode) tr("New 2FA code") else tr("2FA code added")
    val f = p.secondFactor
    if (edit && "second_factor" in sets && f != null && f != current.secondFactor)
        lines += tr("Other two-factor: {0}", listOf(say(uniffi.vulti_ffi.secondFactorLabel(f.method)), f.detail).filter { it.isNotEmpty() }.joinToString(" · "))
    return lines
}

/** A held save's password line: "New password" only when the login never had it; null when it is the same. */
fun pendingPasswordLine(p: uniffi.vulti_ffi.PendingPassword): String? {
    fun day(t: ULong) = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(t.toLong() * 1000))
    return when (p) {
        is uniffi.vulti_ffi.PendingPassword.Same -> null
        is uniffi.vulti_ffi.PendingPassword.Earlier -> tr("Earlier password, used until {0}", day(p.until))
        is uniffi.vulti_ffi.PendingPassword.Older -> tr("Older password, saved before the change on {0}", day(p.changed))
        is uniffi.vulti_ffi.PendingPassword.New -> tr("New password")
    }
}

/** The pending-saves banner and page title. */
fun pendingTitle(n: Int): String = trn(n, "{0} saved logins to review")
