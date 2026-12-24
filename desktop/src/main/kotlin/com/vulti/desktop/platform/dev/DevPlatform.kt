// The development platform: macOS (where the desktop app is only built and
// tested), VULTI_DEV=1 anywhere, and the tests. Software P-256 keys in files,
// no hardware and no real user check, so Settings says
// "Software (file, development only)". Never the product.
//
// Its browser registration is `com.vulti.host.dev` (Chrome host names allow
// only a-z, 0-9, '_' and '.'), so it never replaces the real Mac app's
// `com.vulti.host`; the extension talks to the dev app only after its
// NATIVE_HOST is changed to that name.
package com.vulti.desktop.platform.dev

import com.sun.jna.Library
import com.sun.jna.Native
import com.vulti.desktop.core.Fs
import com.vulti.desktop.platform.Accounts
import com.vulti.desktop.platform.BrowserTarget
import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import com.vulti.desktop.platform.Platform
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.UserCheck
import com.vulti.desktop.platform.common.Ec
import com.vulti.desktop.platform.common.PqSeedBlob
import com.vulti.desktop.platform.common.SoftIdentityKey
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.CopyOnWriteArrayList

/** The key pair kept under [name] in [secrets] (PKCS#8 then X9.63), made on first use. */
internal fun loadKeyPair(secrets: SecretStore, name: String): Pair<PrivateKey, ByteArray> {
    secrets.get(name)?.let { blob ->
        val n = ((blob[0].toInt() and 0xff) shl 8) or (blob[1].toInt() and 0xff)
        val pk8 = blob.copyOfRange(2, 2 + n)
        val pub = blob.copyOfRange(2 + n, blob.size)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pk8)) to pub
    }
    val pair = Ec.generate()
    val pk8 = pair.private.encoded
    val pub = Ec.x963(pair.public as ECPublicKey)
    secrets.put(name, byteArrayOf((pk8.size shr 8).toByte(), pk8.size.toByte()) + pk8 + pub)
    return pair.private to pub
}

/**
 * A software device key that works only inside the window opened by
 * [authorize], like the Android keystore's 15 s window.
 */
class SoftwareDeviceKey(
    private val private: PrivateKey,
    override val publicKey: ByteArray,
    override val protection: KeyProtection = KeyProtection.SOFTWARE_FILE,
) : DeviceKey {
    @Volatile private var until = 0L

    override fun authorize(windowMs: Long) { until = System.currentTimeMillis() + windowMs }
    override fun revoke() { until = 0L }

    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        if (System.currentTimeMillis() > until) throw VultiException.DeviceKey("user not authenticated")
        return Ec.ecdh(private, peerPublicKey)
    }

    companion object {
        fun ephemeral(): SoftwareDeviceKey = Ec.generate().let { SoftwareDeviceKey(it.private, Ec.x963(it.public as ECPublicKey)) }
    }
}

/** Secrets as files with owner-only permissions (0600 in a 0700 folder). */
class FileSecretStore(private val dir: Path) : SecretStore {
    init { Fs.ensureDir(dir) }

    private fun file(name: String): Path {
        require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it in "._-" } && !name.startsWith(".")) { "bad secret name" }
        return dir.resolve(name)
    }

    @Synchronized override fun get(name: String): ByteArray? = file(name).takeIf { Files.isRegularFile(it) }?.let { Files.readAllBytes(it) }
    @Synchronized override fun put(name: String, value: ByteArray) = Fs.writeAtomic(file(name), value)
    @Synchronized override fun delete(name: String) { Files.deleteIfExists(file(name)) }
}

/**
 * The person at the keyboard, in development: says yes, unless a test set
 * [answer]. [asked] collects the reasons shown, in order.
 */
class DevUserCheck : UserCheck {
    @Volatile var answer: (String) -> Boolean = { true }
    val asked = CopyOnWriteArrayList<String>()
    override fun available() = true
    override fun verify(reason: String): Boolean { asked.add(reason); return answer(reason) }
}

/** POSIX accounts through libc (macOS in development; the same calls exist on Linux). */
class PosixAccounts : Accounts {
    private interface C : Library {
        fun getuid(): Int
    }
    private val c: C by lazy { Native.load("c", C::class.java) }

    override val currentUid: Long get() = c.getuid().toLong() and 0xffffffffL

    override fun name(uid: Long): String? = try {
        val p = ProcessBuilder("id", "-un", uid.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor() == 0 && out.isNotEmpty()) out else null
    } catch (e: Exception) {
        null
    }

    override fun ownerOf(path: Path): Long? = try {
        (Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
    } catch (e: Exception) {
        null
    }

    override fun makeSharedDir(path: Path) {
        Files.createDirectories(path)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxrwxrwx"))
    }

    override fun makeSharedFile(path: Path, data: ByteArray) {
        Fs.writeAtomic(path, data)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"))
    }
}

class DevPlatform(
    override val dataDir: Path = defaultDir(),
    override val sharedDir: Path? = null,
    /** Development: the name other devices show. */
    private val devName: String? = null,
    /** Tests stand in other accounts here (who owns what in [sharedDir]). */
    override val accounts: Accounts = defaultAccounts(),
) : Platform {
    override val name: String get() = "macOS (development)".takeIf { isMac } ?: "Development"

    init { Fs.ensureDir(dataDir) }

    override val secrets: SecretStore = FileSecretStore(dataDir.resolve("secrets"))

    override val identityKey: IdentityKeyProvider by lazy {
        loadKeyPair(secrets, "identity.key").let { (k, pub) -> SoftIdentityKey(pub, k, PqSeedBlob.loadOrCreate(secrets, "identity-pq.key")) }
    }

    override val deviceKey: SoftwareDeviceKey by lazy {
        loadKeyPair(secrets, "device.key").let { (k, pub) -> SoftwareDeviceKey(k, pub) }
    }

    override val userCheck = DevUserCheck()

    private val lockListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Development and tests: the session locks (screen lock, sleep) now. */
    fun lockSession() = lockListeners.forEach { it() }

    override fun onSessionLock(onLock: () -> Unit): AutoCloseable {
        lockListeners.add(onLock)
        return AutoCloseable { lockListeners.remove(onLock) }
    }

    // The dev app keeps its own socket and host name, so it never takes the
    // installed app's place. VULTI_DEV_BROWSER=1 on Linux (a test machine with
    // no installed Vulti) makes it stand in for the installed app: it listens
    // where vulti-relay looks and registers the real host name, so the stock
    // extension reaches it.
    override val browserSocket: Path
        get() = if (!standIn) dataDir.resolve("browser.sock")
        else com.vulti.desktop.platform.linux.LinuxPaths.browserSocket(
            { System.getenv(it) },
            com.vulti.desktop.platform.linux.LinuxPaths.dataDir({ System.getenv(it) }, Paths.get(System.getProperty("user.home"))),
        ).also { sock -> try { Fs.ensureDir(sock.parent) } catch (_: Exception) {} }

    override val deviceName: String get() = devName ?: super.deviceName

    /** Development: VULTI_DEV_CAMERA=<picture> gives a camera showing that picture; unset, none. Tests set their own. */
    @Volatile var camera: () -> com.vulti.desktop.platform.Camera? = { DevCamera.fromEnv() }
    /** Wi-Fi Join for tests (null: none, as on the Mac). */
    @Volatile var wifiJoin: com.vulti.desktop.platform.WifiJoin? = null
    override val wifi: com.vulti.desktop.platform.WifiJoin? get() = wifiJoin

    override fun openCamera(): com.vulti.desktop.platform.Camera? = camera()

    /** Every reminder shown (its text) and cleared (null), in order: what the tests look at. */
    val reminders = java.util.concurrent.CopyOnWriteArrayList<String?>()
    /** The reminder's click, as the tests press it. */
    @Volatile var reminderOpen: () -> Unit = {}

    /** Recorded; in development (not in the tests) also shown through the tray. */
    override fun showReminder(text: String, onOpen: () -> Unit, onClosed: () -> Unit) {
        reminders += text
        reminderOpen = onOpen
        if (System.getProperty("vulti.test") == null) super.showReminder(text, onOpen, onClosed)
    }

    override fun clearReminder() {
        reminders += null
        if (System.getProperty("vulti.test") == null) super.clearReminder()
    }

    /** Chrome, Brave and Firefox on macOS, under the dev host name. Standing in on Linux: the installed app's registration. */
    override fun registerBrowserHost(relay: Path, extensionId: String, firefoxId: String): List<BrowserTarget> {
        if (standIn) return com.vulti.desktop.platform.linux.LinuxPlatform().registerBrowserHost(relay, extensionId, firefoxId)
        val support = Paths.get(System.getProperty("user.home")).resolve("Library/Application Support")
        // name, the folder that exists once it has run, its NativeMessagingHosts folder, who may connect.
        val browsers = listOf(
            listOf("Chrome", "Google/Chrome", "Google/Chrome/NativeMessagingHosts"),
            listOf("Brave", "BraveSoftware/Brave-Browser", "BraveSoftware/Brave-Browser/NativeMessagingHosts"),
            listOf("Firefox", "Firefox", "Mozilla/NativeMessagingHosts"),
        )
        return browsers.map { (browser, dir, hostsDir) ->
            val installed = Files.isDirectory(support.resolve(dir))
            if (installed) {
                val hosts = support.resolve(hostsDir)
                Files.createDirectories(hosts)
                val allow = if (browser == "Firefox") "allowed_extensions" to listOf(firefoxId)
                    else "allowed_origins" to com.vulti.desktop.platform.common.NativeHost.chromiumOrigins(extensionId)
                val manifest = com.vulti.engine.Json.write(linkedMapOf(
                    "name" to HOST_NAME,
                    "description" to "Vulti (development)",
                    "path" to relay.toAbsolutePath().toString(),
                    "type" to "stdio",
                    allow,
                ))
                Fs.writeAtomic(hosts.resolve("$HOST_NAME.json"), manifest.toByteArray())
            }
            BrowserTarget(browser, installed)
        }
    }

    override fun open(target: String) {
        val cmd = when {
            isMac -> listOf("open", target)
            isWindows -> listOf("cmd", "/c", "start", "", target)
            else -> listOf("xdg-open", target)
        }
        try { ProcessBuilder(cmd).start() } catch (e: Exception) {}
    }

    companion object {
        const val HOST_NAME = "com.vulti.host.dev"
        private val isMac = System.getProperty("os.name").orEmpty().lowercase().startsWith("mac")
        private val isLinux = System.getProperty("os.name").orEmpty().lowercase().startsWith("linux")
        private val isWindows = System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")
        /** VULTI_DEV_BROWSER=1 on Linux, outside the tests: the dev app takes the installed app's browser socket and host. */
        private val standIn: Boolean
            get() = isLinux && System.getProperty("vulti.test") == null && System.getenv("VULTI_DEV_BROWSER") == "1"

        /** POSIX accounts on macOS/Linux; a no-Win32 stand-in on Windows so VULTI_DEV=1 can unlock on a Server VM. */
        fun defaultAccounts(): Accounts = if (isWindows) DevWindowsAccounts() else PosixAccounts()

        /**
         * VULTI_DATA_DIR, else ~/Library/Application Support/Vulti-Desktop (macOS),
         * %LOCALAPPDATA%\Vulti-Desktop-dev (Windows) or ~/.vulti-desktop-dev.
         */
        fun defaultDir(): Path {
            System.getenv("VULTI_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { return Paths.get(it) }
            val home = Paths.get(System.getProperty("user.home"))
            if (isMac) return home.resolve("Library/Application Support/Vulti-Desktop")
            if (isWindows) {
                val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
                    ?: home.resolve("AppData/Local")
                return local.resolve("Vulti-Desktop-dev")
            }
            return home.resolve(".vulti-desktop-dev")
        }
    }
}

/**
 * Accounts for VULTI_DEV=1 on Windows: no Win32 calls, so a Server VM with
 * no Windows Hello can still walk the vault UI. Owner is always this process.
 */
class DevWindowsAccounts : Accounts {
    override val currentUid: Long = 1
    override fun name(uid: Long) = if (uid == currentUid) System.getProperty("user.name") else null
    override fun ownerOf(path: Path) = if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) currentUid else null
    override fun makeSharedDir(path: Path) { Files.createDirectories(path) }
    override fun makeSharedFile(path: Path, data: ByteArray) = Fs.writeAtomic(path, data)
}
