// The Linux platform (x86_64 and aarch64, glibc 2.28+; GNOME, KDE and
// others). See Platform.kt for the contract, and the files beside this one:
//   TpmKeys        device + identity keys in the TPM 2.0 (/dev/tpmrm0)
//   SecretService  the system keyring (libsecret)
//   Polkit         UserCheck
//   LinuxAccounts  the shared folder /var/lib/vulti/shared
//   LinuxSession   lock on screen lock, user switch, sleep (logind, screensaver)
//
// Keys, as chosen for this app: "TPM2, else Secret Service". The first
// that works is recorded ("keys.kind" in the SecretStore) and used from
// then on; a recorded kind that stops working is an error, never a silent
// switch to new keys. A software key in a plain file exists only with
// VULTI_DEV=1 (note: PlatformFactory sends VULTI_DEV=1 to DevPlatform, so
// that branch is reached only when LinuxPlatform is constructed directly).
// With neither TPM nor keyring, the device key reports
// unavailableReason = NO_KEYS_MESSAGE and the app should show it.
//
// SecretStore: the Secret Service when one answers on first use, else
// files 0600 under dataDir/secrets (TPM blobs are fine there; they are
// useless off this TPM). Which one was chosen is recorded in
// dataDir/secrets.backend, so a keyring that is not running yet at a later
// login makes the store fail instead of silently starting over in files.
//
// The constructor touches no native code and does not fail on a machine
// without TPM, keyring or polkit agent.
//
// Written on a Mac: nothing in platform/linux has run on Linux yet.
// desktop/PLATFORM-TESTING.md is the checklist for a real machine.
package com.vulti.desktop.platform.linux

import com.vulti.engine.tr
import com.vulti.desktop.platform.Accounts
import com.vulti.desktop.platform.BrowserTarget
import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import com.vulti.desktop.platform.Platform
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.UserCheck
import com.vulti.desktop.platform.common.Ec
import com.vulti.desktop.platform.common.PqSeedBlob
import com.vulti.desktop.platform.common.GatedUserCheck
import com.vulti.desktop.platform.common.KeyWindow
import com.vulti.desktop.platform.common.LazyDeviceKey
import com.vulti.desktop.platform.common.LazyIdentityKey
import com.vulti.desktop.platform.common.NativeHost
import com.vulti.desktop.platform.common.OpenTarget
import com.vulti.desktop.platform.common.OwnerFiles
import com.vulti.desktop.platform.common.SecretFiles
import com.vulti.desktop.platform.common.SoftDeviceKey
import com.vulti.desktop.platform.common.SoftIdentityKey
import com.vulti.desktop.platform.common.SoftKeyBlob
import com.vulti.desktop.platform.common.UserCheckGate
import com.vulti.desktop.platform.common.wipe
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/** Where things go on Linux. Pure (environment passed in), tested in LinuxPathsTest. */
object LinuxPaths {
    fun dataDir(env: (String) -> String?, home: Path): Path =
        absolute(env("XDG_DATA_HOME"))?.resolve("vulti") ?: home.resolve(".local/share/vulti")

    fun configHome(env: (String) -> String?, home: Path): Path = absolute(env("XDG_CONFIG_HOME")) ?: home.resolve(".config")

    /** $XDG_RUNTIME_DIR/vulti/browser.sock, else <dataDir>/browser.sock. */
    fun browserSocket(env: (String) -> String?, dataDir: Path): Path =
        absolute(env("XDG_RUNTIME_DIR"))?.resolve("vulti")?.resolve("browser.sock") ?: dataDir.resolve("browser.sock")

    /** The XDG spec ignores relative values. */
    private fun absolute(v: String?): Path? = v?.takeIf { it.startsWith("/") }?.let { Paths.get(it) }

    const val SHARED_DIR = "/var/lib/vulti/shared"
}

/** The SecretStore choice, made once and recorded. */
internal class LinuxSecrets(private val dataDir: Path) : SecretStore {
    private val record = dataDir.resolve("secrets.backend")
    private val files = SecretFiles(dataDir.resolve("secrets"))

    private val store: SecretStore by lazy {
        val recorded = try { String(Files.readAllBytes(record)).trim() } catch (e: Exception) { null }
        when (recorded) {
            SERVICE -> SecretService.open() ?: throw VultiException.Other(tr("the system keyring (Secret Service) is not running"))
            FILES -> files
            else -> {
                val service = SecretService.open()
                OwnerFiles.ensureDir(dataDir)
                OwnerFiles.writeAtomic(record, (if (service != null) SERVICE else FILES).toByteArray())
                service ?: files
            }
        }
    }

    override fun get(name: String): ByteArray? = store.get(name)
    override fun put(name: String, value: ByteArray) = store.put(name, value)
    override fun delete(name: String) = store.delete(name)

    private companion object {
        const val SERVICE = "secret-service"
        const val FILES = "files"
    }
}

class LinuxPlatform : Platform {
    override val name: String get() = "Linux"

    private val env: (String) -> String? = System::getenv
    private val home: Path = Paths.get(System.getProperty("user.home"))

    override val dataDir: Path = LinuxPaths.dataDir(env, home).also {
        try { OwnerFiles.ensureDir(it) } catch (e: Exception) {}
    }

    override val sharedDir: Path? = Paths.get(LinuxPaths.SHARED_DIR).takeIf { Files.isDirectory(it) }

    private val linuxSecrets = LinuxSecrets(dataDir)
    override val secrets: SecretStore get() = linuxSecrets

    private val gate = UserCheckGate()
    private val window = KeyWindow(gate)
    private val polkit = Polkit()
    override val userCheck: UserCheck = GatedUserCheck(gate, { polkit.available() }, { polkit.verify(it) })

    private val dev = com.vulti.desktop.platform.vultiDevEnabled()

    /** Both keys, from the same place. Opened on first use. */
    private val keys: Pair<DeviceKey, IdentityKeyProvider> by lazy { openKeys() }

    private fun openKeys(): Pair<DeviceKey, IdentityKeyProvider> {
        val kind = secrets.get(KIND)?.toString(Charsets.UTF_8)
        fun record(k: String) { if (kind != k) secrets.put(KIND, k.toByteArray()) }
        val noTpm = System.getenv("VULTI_NO_TPM") == "1"
        if (kind == TPM || (kind == null && !noTpm && TpmLibs.deviceProblem() == null)) {
            try {
                val (tpm, children) = TpmKeys.open(secrets)
                record(TPM)
                // The ML-DSA seed is a software key in the same store as the TPM blobs (keyring or 0600 file), not sealed by the TPM.
                return TpmDeviceKey(tpm, children.first, window) to TpmIdentityKey(tpm, children.second, PqSeedBlob.loadOrCreate(secrets))
            } catch (e: Exception) {
                if (kind == TPM) throw VultiException.DeviceKey(tr("the TPM is not usable now ({0})", e.message))
            }
        }
        if (kind == KEYRING || kind == null) {
            val service = SecretService.open()
            if (service != null) {
                record(KEYRING)
                return software(service, KeyProtection.SOFTWARE_KEYRING)
            }
            if (kind == KEYRING) throw VultiException.DeviceKey(tr("the system keyring (Secret Service) is not running"))
        }
        if (dev && (kind == FILE || kind == null)) {
            val files = SecretFiles(dataDir.resolve("dev-keys"))
            record(FILE)
            return software(files, KeyProtection.SOFTWARE_FILE)
        }
        throw VultiException.DeviceKey(NO_KEYS_MESSAGE)
    }

    private fun software(store: SecretStore, protection: KeyProtection): Pair<DeviceKey, IdentityKeyProvider> {
        val (dScalar, dPub) = SoftKeyBlob.loadOrCreate(store, SOFT_DEVICE)
        dScalar.wipe()
        // Later loads never create: a key that vanished from the keyring must
        // fail, not be replaced by one that no longer matches dPub.
        val device = SoftDeviceKey(dPub, protection, window) { SoftKeyBlob.loadScalar(store, SOFT_DEVICE) }
        val (iScalar, iPub) = SoftKeyBlob.loadOrCreate(store, SOFT_IDENTITY)
        val identity = try { SoftIdentityKey(iPub, Ec.privateKey(iScalar), PqSeedBlob.loadOrCreate(store)) } finally { iScalar.wipe() }
        return device to identity
    }

    private val lazyDeviceKey = LazyDeviceKey(window) { keys.first }
    override val deviceKey: DeviceKey get() = lazyDeviceKey
    override val identityKey: IdentityKeyProvider = LazyIdentityKey { keys.second }

    override val accounts: Accounts = LinuxAccounts()

    private val notifier by lazy { LinuxNotifier() }

    /** The daily reminder: org.freedesktop.Notifications on the session bus, else the tray (LinuxNotifications.kt). */
    override fun showReminder(text: String, onOpen: () -> Unit, onClosed: () -> Unit) = notifier.show(text, onOpen, onClosed)
    override fun clearReminder() = notifier.clear()

    override fun onSessionLock(onLock: () -> Unit): AutoCloseable = LinuxSessionWatcher {
        lazyDeviceKey.revoke()
        onLock()
    }

    override val browserSocket: Path
        get() = LinuxPaths.browserSocket(env, dataDir).also { sock ->
            try { OwnerFiles.ensureDir(sock.parent) } catch (e: Exception) {}
        }

    /**
     * Manifests for every browser whose config folder exists (as the Mac
     * does for Brave). Flatpak browsers get a wrapper that leaves the
     * sandbox with flatpak-spawn (see NativeHost.LinuxLocation). Returns the
     * four native browsers and Firefox always, Flatpak ones only when
     * installed, and a Snap or Flatpak Firefox as "Not supported" (see
     * NativeHost.linuxSandboxedFirefox).
     */
    override fun registerBrowserHost(relay: Path, extensionId: String, firefoxId: String): List<BrowserTarget> {
        val relayPath = relay.toAbsolutePath().toString()
        val out = mutableListOf<BrowserTarget>()
        val configHome = LinuxPaths.configHome(env, home)
        fun writeManifest(dir: Path, manifest: ByteArray) {
            Files.createDirectories(dir)
            val file = dir.resolve("${NativeHost.NAME}.json")
            val current = try { Files.readAllBytes(file) } catch (e: Exception) { null }
            if (current == null || !current.contentEquals(manifest)) OwnerFiles.writeAtomic(file, manifest, "rw-r--r--")
        }
        for (loc in NativeHost.linuxLocations(home, configHome)) {
            val installed = Files.isDirectory(loc.configDir, LinkOption.NOFOLLOW_LINKS)
            if (installed) {
                try {
                    val target = if (loc.flatpakId != null) {
                        val wrapperDir = home.resolve(".var/app/${loc.flatpakId}/data/vulti")
                        Files.createDirectories(wrapperDir)
                        val wrapper = wrapperDir.resolve("vulti-relay")
                        OwnerFiles.writeAtomic(wrapper, NativeHost.flatpakWrapper(relayPath).toByteArray(), "rwx------")
                        wrapper.toString()
                    } else {
                        relayPath
                    }
                    writeManifest(loc.manifestDir, NativeHost.manifest(target, extensionId).toByteArray())
                } catch (e: Exception) {
                    // Reported through `installed`; nothing secret in the failure.
                }
            }
            if (loc.flatpakId == null || installed) out += BrowserTarget(loc.name, installed)
        }
        val firefox = NativeHost.linuxFirefox(home, configHome)
        val firefoxInstalled = firefox.profileDirs.any { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        val (register, note) = NativeHost.linuxFirefoxRow(firefoxInstalled, Files.isDirectory(firefox.legacyHome, LinkOption.NOFOLLOW_LINKS))
        if (register) {
            try {
                writeManifest(firefox.manifestDir, NativeHost.firefoxManifest(relayPath, firefoxId).toByteArray())
            } catch (e: Exception) {}
        }
        out += BrowserTarget("Firefox", firefoxInstalled, note)
        for ((name, dir) in NativeHost.linuxSandboxedFirefox(home)) {
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) out += BrowserTarget(name, true, NativeHost.NOT_SUPPORTED)
        }
        return out
    }

    override val wifi: com.vulti.desktop.platform.WifiJoin? get() = if (LinuxWifi.available) LinuxWifi else null

    override fun copyToClipboard(text: String, secret: Boolean) {
        if (secret) try {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(SecretText(text), null)
            return
        } catch (e: Exception) {
            // Copied without the mark, then.
        }
        super.copyToClipboard(text, secret)
    }

    override fun open(target: String) {
        val refused = OpenTarget.refuse(target) { p -> p.startsWith("/") && Files.exists(Paths.get(p)) }
        if (refused != null) return
        try {
            ProcessBuilder("xdg-open", target)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: Exception) {}
    }

    /** V4L2 (V4l2Camera): the first capture device giving YUYV or MJPEG; null when none can be opened. */
    override fun openCamera(): com.vulti.desktop.platform.Camera? = try {
        V4l2Camera.open()
    } catch (e: Throwable) {
        com.vulti.desktop.platform.common.Cameras.none(e.javaClass.simpleName)
    }

    companion object {
        val NO_KEYS_MESSAGE: String get() = tr("Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)")
        private const val KIND = "keys.kind"
        private const val TPM = "tpm"
        private const val KEYRING = "keyring"
        private const val FILE = "file"
        private const val SOFT_DEVICE = "soft.device.v1"
        private const val SOFT_IDENTITY = "soft.identity.v1"
    }

}
