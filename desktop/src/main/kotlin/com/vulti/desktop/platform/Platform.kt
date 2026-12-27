// The seam between the desktop app (Windows, Linux; macOS only as a
// development target) and the operating system. Everything the app needs
// from the OS goes through here, so that the core, the UI and the tests are
// the same on every system. `Platform.current()` picks the implementation.
//
// The desktop takes the Mac's role in docs/APP-PROTOCOL.md: device id 1,
// setup host, browser extension host, always the host of an unlock.
//
// Contract notes (implementations must keep them):
// - Keys are P-256. Public keys are X9.63 uncompressed (65 bytes, 0x04|X|Y).
//   `DeviceKeyProvider.ecdh` returns the raw 32-byte x-coordinate, no KDF.
//   `IdentityKeyProvider.sign` returns DER ECDSA over SHA-256.
// - The device key is usable only inside a window opened by a successful
//   `UserCheck.verify` (like Android's 15 s keystore window). Outside the
//   window `ecdh` throws `VultiException.DeviceKey`. Where the hardware can
//   enforce the user check itself, it does so too; `keyProtection` says what
//   actually protects the key, and Settings shows it.
// - Nothing here logs a secret, a vault name, or a key.
package com.vulti.desktop.platform

import com.vulti.engine.shown
import com.vulti.engine.say
import uniffi.vulti_ffi.DeviceKeyProvider
import uniffi.vulti_ffi.IdentityKeyProvider
import java.nio.file.Path

/** What actually protects the device key, as Settings shows it. */
enum class KeyProtection(private val en: String) {
    /** Windows: TPM 2.0 via the Microsoft Platform Crypto Provider. Linux: TPM 2.0 via /dev/tpmrm0. */
    TPM("TPM"),
    /** A software key, encrypted at rest by the OS (Windows DPAPI, Linux Secret Service). */
    SOFTWARE_KEYRING(shown("Software (system keyring)")),
    /** A software key in a file with owner-only permissions. Development and tests only. */
    SOFTWARE_FILE("Software (file, development only)");

    val label: String get() = say(en)
}

/** Asks the person at the keyboard to prove it is them (Windows Hello, the account password, polkit). */
interface UserCheck {
    /** True if the system can ask at all (Windows Hello set up, a polkit agent running, ...). */
    fun available(): Boolean

    /**
     * Blocks until the person answers. [reason] is shown in the system dialog
     * ("Get example.com", "Unlock home"). True opens the device key's window.
     */
    fun verify(reason: String): Boolean

    /**
     * Why the system can never ask until the user sets something up, as a
     * sentence the UI shows on the locked home; verify is not tried while
     * it is set. Windows: no Windows Hello PIN. Null elsewhere: a missing
     * polkit agent on Linux can come back, so verify is still tried.
     */
    fun unavailableReason(): String? = null

    /**
     * The app's main window, so the system dialog opens in front of it and
     * belongs to it (Windows Hello needs the HWND). The UI calls it once the
     * window exists. Default: ignored.
     */
    fun attachWindow(window: java.awt.Window) {}
}

/** The device's quick-tier key (docs/SPEC.md 8.1 `DeviceKeyProvider`). Created on first use. */
interface DeviceKey : DeviceKeyProvider {
    val publicKey: ByteArray
    val protection: KeyProtection
    /** Opens the window in which `ecdh` works (called by the app after `UserCheck.verify`). */
    fun authorize(windowMs: Long)
    /** Closes the window now (lock, screen lock). */
    fun revoke()

    /**
     * Why no device key can be made on this computer, as a sentence the UI
     * shows ("Vulti needs a TPM or a system keyring ..."), or null when it
     * can. When non-null, `publicKey`, `protection` and `ecdh` throw
     * `VultiException.DeviceKey` with this text. Default: null.
     */
    val unavailableReason: String? get() = null
}

/** Small per-user secrets the app keeps between runs (wrapped key handles, never vault data). */
interface SecretStore {
    fun get(name: String): ByteArray?
    fun put(name: String, value: ByteArray)
    fun delete(name: String)
}

/**
 * One browser the native-messaging host can be registered with. [note] set:
 * this browser was found but is not registered, and why (e.g. "Not
 * supported" for a Snap or Flatpak Firefox).
 */
data class BrowserTarget(val name: String, val installed: Boolean, val note: String? = null)

/** Who may write in the folder shared between OS accounts (docs/APP-PROTOCOL.md "Mac accounts: the shared folder"). */
interface Accounts {
    /** This account's numeric id (Linux uid; Windows: the RID of the user's SID). */
    val currentUid: Long
    /** The display name of an account, or null if there is none with that id. */
    fun name(uid: Long): String?
    /** The account that owns [path] (not following links), or null. Trust in shared files comes only from this. */
    fun ownerOf(path: Path): Long?
    /**
     * Makes a folder in the shared area that every account can create files
     * in (Linux 0777 under a 1777 parent; Windows an ACL granting Users
     * create-files), and files that every account can read but only their
     * creator can change.
     */
    fun makeSharedDir(path: Path)
    fun makeSharedFile(path: Path, data: ByteArray)
}

/** A camera opened for Scan. Frames are decoded by the core (`QrCodes.decode`). */
/** A Wi-Fi item's network, as Join gives it to the system. [security]: "WPA", "WEP" or "None", as stored. */
class WifiNetwork(val ssid: String, val password: String, val security: String)

fun interface WifiJoin {
    /** Blocks until connected (null) or failed (the reason, for "Couldn't join <name>: <reason>"). */
    fun join(n: WifiNetwork): String?
}

interface Camera : AutoCloseable {
    /** The next frame, blocking up to about a frame time; null when none came. */
    fun frame(): java.awt.image.BufferedImage?
}

internal fun defaultDeviceName(): String {
    val env = System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME")
    val name = env?.takeIf { it.isNotBlank() } ?: try {
        java.net.InetAddress.getLocalHost().hostName
    } catch (e: Exception) {
        null
    }
    // "box.local" -> "box": the other devices show it in one short line.
    val computer = name?.substringBefore('.')?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: "PC"
    // "dev@box": copies in two accounts on one computer show up apart.
    val user = System.getProperty("user.name")?.trim()?.take(32)
    return if (user.isNullOrEmpty()) computer else "$user@$computer"
}

interface Platform {
    /** "Windows", "Linux", or "macOS (development)". */
    val name: String
    /** Per-user app data (%LOCALAPPDATA%\Vulti, $XDG_DATA_HOME/vulti, ~/Library/Application Support/Vulti-Desktop). Owner-only. */
    val dataDir: Path
    /** Folder shared by all accounts on this computer, or null if this system has none (C:\Users\Public\Vulti, /var/lib/vulti/shared). */
    val sharedDir: Path?

    val identityKey: IdentityKeyProvider
    val deviceKey: DeviceKey
    val userCheck: UserCheck
    val secrets: SecretStore
    val accounts: Accounts

    /**
     * Calls [onLock] when the session should lock: screen lock, sleep, user
     * switch, logoff (Windows WTS session notifications / power events;
     * Linux logind Lock / PrepareForSleep and the session's screensaver).
     * Close the result to stop.
     */
    fun onSessionLock(onLock: () -> Unit): AutoCloseable

    /**
     * Where the browser relay reaches the app: a Unix domain socket path
     * (Linux, and Windows 10 1803+ AF_UNIX), in a per-user folder only this
     * account can open.
     */
    val browserSocket: Path

    /**
     * Writes the native-messaging host registration `com.vulti.host` for
     * every supported browser that is installed (Chrome, Brave, Edge,
     * Chromium, Firefox), pointing at [relay] and allowing only [extensionId]
     * and the earlier id (Chromium browsers, `allowed_origins`) or [firefoxId] (Firefox,
     * `allowed_extensions`).
     * Windows: a manifest file plus the HKCU registry key per browser.
     * Linux: the manifest in each browser's NativeMessagingHosts folder
     * (Firefox: ~/.mozilla/native-messaging-hosts).
     */
    fun registerBrowserHost(
        relay: Path,
        extensionId: String,
        firefoxId: String = com.vulti.desktop.platform.common.NativeHost.FIREFOX_EXTENSION_ID,
    ): List<BrowserTarget>

    /** Opens a URL or file with the system's default handler. */
    fun open(target: String)

    // ---- Added by the core, each with a default the platforms may override ----

    /**
     * This computer's name as the other devices show it ("Linked to <name>",
     * "Finding <name>"). Default: the host name, else "PC".
     */
    val deviceName: String
        get() = defaultDeviceName()

    /**
     * Puts [text] on the clipboard. [secret]: a password or code, which the
     * core clears again after 60 s; a platform that can keep it out of
     * clipboard history and sync (Windows: ExcludeClipboardContentFromMonitorProcessing,
     * CanIncludeInClipboardHistory = 0) does so. Default: AWT, no history flags.
     */
    fun copyToClipboard(text: String, secret: Boolean) {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
    }

    /** What is on the clipboard as text, or null (the core clears only what it put there). Default: AWT. */
    fun clipboardText(): String? = try {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
    } catch (e: Exception) {
        null
    }

    /** Empties the clipboard. Default: AWT (an empty string). */
    fun clearClipboard() {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(""), null)
    }

    /**
     * The camera, for Scan (the Mac scans with its camera too), or null when
     * there is none or the platform cannot read one; the UI then offers an
     * image file or the clipboard instead. Default: null.
     */
    fun openCamera(): Camera? = null

    /**
     * Join on a Wi-Fi item (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
     * keys"): adds the network to the system's known networks and connects
     * to it, waiting until it is connected or failed. Null when this
     * platform cannot (no Join shown). Windows: the WLAN API; Linux:
     * NetworkManager.
     */
    val wifi: WifiJoin? get() = null

    /**
     * The daily reminder (docs/APP-PROTOCOL.md "Daily reminder: saves not
     * synced yet"), the only notification Vulti sends: one system
     * notification with [text] (it names no vault, site or login), replacing
     * any shown before. [onOpen]: the person clicked it. [onClosed]: it went
     * away (dismissed or expired), where the system says so. Never blocks for
     * long. Default: an AWT tray icon's message (TrayReminder).
     */
    fun showReminder(text: String, onOpen: () -> Unit = {}, onClosed: () -> Unit = {}) {
        com.vulti.desktop.platform.common.TrayReminder.show("Vulti", text, onOpen)
    }

    /** Removes the reminder if it is shown (the inbox is empty, or the setting is off). Default: the tray icon goes. */
    fun clearReminder() {
        com.vulti.desktop.platform.common.TrayReminder.clear()
    }

    companion object {
        /** Set by tests and the dev launcher; otherwise chosen from os.name. */
        @Volatile var override: Platform? = null

        fun current(): Platform = override ?: PlatformFactory.forThisSystem()
    }
}

/**
 * Development / test unlock: only the exact environment value `VULTI_DEV=1`,
 * and never in a packaged app, whatever its environment says.
 */
fun vultiDevEnabled(value: String? = System.getenv("VULTI_DEV"), packaged: Boolean = packagedApp()): Boolean =
    value == "1" && !packaged

/** Started by the launcher jpackage makes (every installer's), which passes its own path; a run from the build tree has none. */
fun packagedApp(): Boolean = System.getProperty("jpackage.app-path") != null
