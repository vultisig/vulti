// The Windows platform (Windows 10 1803+ / 11, x64). See Platform.kt for the
// contract, and the files beside this one for each part:
//   WindowsKeys    device + identity keys: TPM (Platform Crypto Provider),
//                  else the software KSP (DPAPI at rest)
//   WindowsHello   UserCheck: Windows Hello via UserConsentVerifier
//   WindowsAccounts  the shared folder C:\Users\Public\Vulti
//   WindowsSession   lock on screen lock, user switch, logoff, sleep
// The constructor touches no native code: keys open on first use, and a
// machine without a TPM or Windows Hello still constructs (keyProtection /
// userCheck.available() say what is missing).
//
// Written on a Mac: nothing in platform/windows has run on Windows yet.
// desktop/PLATFORM-TESTING.md is the checklist for a real machine.
package com.vulti.desktop.platform.windows

import com.vulti.engine.tr
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.platform.win32.WinUser
import com.vulti.desktop.platform.Accounts
import com.vulti.desktop.platform.BrowserTarget
import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.Platform
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.UserCheck
import com.vulti.desktop.platform.common.GatedUserCheck
import com.vulti.desktop.platform.common.KeyWindow
import com.vulti.desktop.platform.common.LazyDeviceKey
import com.vulti.desktop.platform.common.LazyIdentityKey
import com.vulti.desktop.platform.common.NativeHost
import com.vulti.desktop.platform.common.OpenTarget
import com.vulti.desktop.platform.common.OwnerFiles
import com.vulti.desktop.platform.common.SecretFiles
import com.vulti.desktop.platform.common.UserCheckGate
import uniffi.vulti_ffi.IdentityKeyProvider
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class WindowsPlatform : Platform {
    override val name: String get() = "Windows"

    private val localAppData: Path =
        (System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("user.home"), "AppData", "Local"))

    override val dataDir: Path = localAppData.resolve("Vulti").also {
        // %LOCALAPPDATA% is already owner-only (the user, SYSTEM, Administrators).
        try { Files.createDirectories(it) } catch (e: Exception) {}
    }

    override val sharedDir: Path? =
        (System.getenv("PUBLIC")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) } ?: Paths.get("C:\\Users\\Public"))
            .takeIf { Files.isDirectory(it) }
            ?.resolve("Vulti")

    /** DPAPI (CryptProtectData, current user, no UI), one file per secret, bound to its name by the entropy. */
    override val secrets: SecretStore = SecretFiles(
        dataDir.resolve("secrets"),
        seal = { name, plain -> Crypt32Util.cryptProtectData(plain, entropy(name), CRYPTPROTECT_UI_FORBIDDEN, "Vulti", null) },
        open = { name, sealed -> Crypt32Util.cryptUnprotectData(sealed, entropy(name), CRYPTPROTECT_UI_FORBIDDEN, null) },
    )

    private val gate = UserCheckGate()
    private val window = KeyWindow(gate)
    private val hello = WindowsHello()

    override val userCheck: UserCheck = object : GatedUserCheck(gate, { hello.available() }, { hello.verify(it) }) {
        override fun attachWindow(window: java.awt.Window) = hello.attach(window)
        override fun unavailableReason(): String? =
            if (available()) null else tr("Set up a Windows Hello PIN to use Vulti. Open Settings, then Accounts, then Sign-in options.")
    }

    private val lazyDeviceKey = LazyDeviceKey(window) { WindowsKeys.device(secrets, window) }
    override val deviceKey: DeviceKey get() = lazyDeviceKey

    override val identityKey: IdentityKeyProvider = LazyIdentityKey { WindowsKeys.identity(secrets) }

    override val accounts: Accounts = WindowsAccounts(sharedDir)

    override fun onSessionLock(onLock: () -> Unit): AutoCloseable = WindowsSessionWatcher {
        // Close the key window first, whatever the app does next.
        lazyDeviceKey.revoke()
        onLock()
    }

    /**
     * The daily reminder: a tray icon's message, which Windows 10 and 11 show
     * as a toast and keep in the notification centre. A WinRT toast
     * (ToastNotificationManager.CreateToastNotifier(AUMID)) was not used: it
     * needs the Start-menu shortcut to carry that AUMID (jpackage's does
     * not) and COM activation of WinRT classes through JNA.
     */
    override fun showReminder(text: String, onOpen: () -> Unit, onClosed: () -> Unit) =
        com.vulti.desktop.platform.common.TrayReminder.show("Vulti", text, onOpen)
    override fun clearReminder() = com.vulti.desktop.platform.common.TrayReminder.clear()

    override val browserSocket: Path get() = dataDir.resolve("browser.sock")

    /**
     * Writes %LOCALAPPDATA%\Vulti\com.vulti.host.json and points
     * HKCU\Software\<browser>\NativeMessagingHosts\com.vulti.host at it, for
     * all four browsers: the registry value is harmless where a browser is
     * absent and makes a browser installed later work at once. `installed`
     * reports whether the browser's User Data folder exists. Firefox gets its
     * own manifest (com.vulti.host.firefox.json, allowed_extensions) under
     * HKCU\Software\Mozilla, and counts as installed when %APPDATA%\Mozilla\Firefox exists.
     */
    override fun registerBrowserHost(relay: Path, extensionId: String, firefoxId: String): List<BrowserTarget> {
        val relayPath = relay.toAbsolutePath().toString()
        fun write(file: Path, manifest: ByteArray) {
            val current = try { Files.readAllBytes(file) } catch (e: Exception) { null }
            if (current == null || !current.contentEquals(manifest)) OwnerFiles.writeAtomic(file, manifest)
        }
        val manifestFile = dataDir.resolve("${NativeHost.NAME}.json")
        write(manifestFile, NativeHost.manifest(relayPath, extensionId).toByteArray(Charsets.UTF_8))
        val firefoxFile = dataDir.resolve(NativeHost.WINDOWS_FIREFOX_MANIFEST)
        val firefox = NativeHost.windowsFirefox
        try {
            write(firefoxFile, NativeHost.firefoxManifest(relayPath, firefoxId).toByteArray(Charsets.UTF_8))
            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, firefox.registryKey)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, firefox.registryKey, "", firefoxFile.toString())
        } catch (e: Exception) {
            // As for the others: reported through `installed` only.
        }
        val firefoxInstalled = Files.isDirectory(roamingAppData.resolve(firefox.userData))
        return NativeHost.windowsBrowsers.map { b ->
            try {
                Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, b.registryKey)
                Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, b.registryKey, "", manifestFile.toString())
            } catch (e: Exception) {
                // Reported through `installed` only; nothing secret in the failure.
            }
            BrowserTarget(b.name, Files.isDirectory(localAppData.resolve(b.userData)))
        } + BrowserTarget(firefox.name, firefoxInstalled)
    }

    /** %APPDATA% (roaming), where Firefox keeps its profiles. */
    private val roamingAppData: Path
        get() = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("user.home"), "AppData", "Roaming")

    override val wifi: com.vulti.desktop.platform.WifiJoin get() = WindowsWifi

    override fun open(target: String) {
        val refused = OpenTarget.refuse(target) { p ->
            try { Files.exists(Paths.get(p)) && Paths.get(p).isAbsolute } catch (e: Exception) { false }
        }
        if (refused != null) return
        try {
            Shell32.INSTANCE.ShellExecute(null, "open", target, null, null, WinUser.SW_SHOWNORMAL)
        } catch (e: Exception) {}
    }

    override fun copyToClipboard(text: String, secret: Boolean) {
        if (secret) {
            val ok = try { WindowsClipboard.copySecret(text) } catch (e: Throwable) { false }
            if (ok) return
        }
        super.copyToClipboard(text, secret)
    }

    /** Media Foundation (MfCamera): the first video-capture device, as RGB32; null when none can be opened. */
    override fun openCamera(): com.vulti.desktop.platform.Camera? = try {
        MfCamera.open()
    } catch (e: Throwable) {
        com.vulti.desktop.platform.common.Cameras.none(e.javaClass.simpleName)
    }

    private companion object {
        const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
        fun entropy(name: String) = ("vulti/secret/v1\u0000$name").toByteArray(Charsets.UTF_8)
    }
}
