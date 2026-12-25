// One device of the update check: the DesktopModel of an installed Vulti,
// driven from stdin. Each line in is a JSON object with "do"; each line out
// that starts with "=" is its answer. The same source is compiled against the
// old and the new version's jars (build.gradle.kts).
//
//   java -cp driver.jar:<app>/* DeviceKt <real|dev> <data dir> <name> <net dir> [browsers]
//
// "real" is this system's platform (its keys, its folders, its browser
// socket), with one change: the person at the keyboard says yes, because a
// CI machine has no Windows Hello and no polkit agent. "dev" is the software
// platform, for the vault's other devices. "browsers": register the installed
// relay with this account's browsers, as the app does when it starts.
//
// The local network is a folder: a device that listens writes its port there,
// so devices of two versions, in two processes, find each other on loopback.
import com.vulti.desktop.core.DesktopModel
import com.vulti.desktop.core.ModelConfig
import com.vulti.desktop.core.Screen
import com.vulti.desktop.platform.Platform
import com.vulti.desktop.platform.UserCheck
import com.vulti.desktop.platform.common.GatedUserCheck
import com.vulti.desktop.platform.common.UserCheckGate
import com.vulti.desktop.platform.dev.DevPlatform
import com.vulti.engine.Advertiser
import com.vulti.engine.EngineConfig
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import com.vulti.engine.Json
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import com.vulti.engine.SyncInstance
import uniffi.vulti_ffi.totpFromSecret
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** This system's platform, with a user check that says yes. The key window still needs that check, as in the app. */
private class Approved(private val real: Platform) : Platform by real {
    private val gate = real.javaClass.getDeclaredField("gate").apply { isAccessible = true }.get(real) as UserCheckGate
    override val userCheck: UserCheck = GatedUserCheck(gate, { true }, { true })
    // `by` does not carry these: the interface's defaults would answer instead.
    override val deviceName: String get() = real.deviceName
}

private class FolderNet(private val dir: Path) {
    private fun put(kind: String, name: String, port: Int): Path {
        val file = dir.resolve("$kind-${name.toByteArray().joinToString("") { "%02x".format(it) }}")
        val tmp = Files.createTempFile(dir, "tmp", "")
        Files.writeString(tmp, port.toString())
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return file
    }

    private fun list(kind: String): Map<String, InetSocketAddress> = Files.newDirectoryStream(dir, "$kind-*").use { files ->
        files.mapNotNull { f ->
            // Gone or half replaced between the listing and the read: seen next time.
            val port = try { Files.readString(f).toInt() } catch (e: Exception) { return@mapNotNull null }
            val name = String(f.fileName.toString().removePrefix("$kind-").chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            name to InetSocketAddress(InetAddress.getLoopbackAddress(), port)
        }.toMap()
    }

    val finder = HubFinder { list("host").map { (n, a) -> HubCandidate(n, a) } }

    fun advertiser() = object : Advertiser {
        private var file: Path? = null
        override fun start(name: String, port: Int) { file = put("host", name, port) }
        override fun stop() { file?.let { Files.deleteIfExists(it) } }
    }

    fun syncAdvertiser() = object : SyncAdvertiser {
        private var file: Path? = null
        override fun start(instance: String, port: Int) { file = put("auto", instance, port) }
        override fun stop() { file?.let { Files.deleteIfExists(it) } }
    }

    fun syncBrowser() = object : SyncBrowser {
        @Volatile private var on = false
        override fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
            on = true
            thread(isDaemon = true) {
                var known = emptyMap<String, InetSocketAddress>()
                while (on) {
                    val now = list("auto")
                    (now.keys - known.keys).forEach { found(SyncInstance(it, now.getValue(it))) }
                    (known.keys - now.keys).forEach(lost)
                    known = now
                    Thread.sleep(200)
                }
            }
        }
        override fun stop() { on = false }
    }
}

/** Every property of the core's records, by name, so a field a version drops or changes shows up in the comparison. */
private fun plain(v: Any?): Any? = when (v) {
    null, is String, is Boolean -> v
    is ByteArray -> v.joinToString("") { "%02x".format(it) }
    is Enum<*> -> v.name
    is List<*> -> v.map(::plain)
    is Map<*, *> -> v.entries.associate { (k, x) -> k.toString() to plain(x) }
    else -> if (v.javaClass.name.startsWith("uniffi.vulti_ffi."))
        v.javaClass.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.associate { f -> f.isAccessible = true; f.name to plain(f.get(v)) }
    else v.toString()
}

fun main(args: Array<String>) {
    val (kind, dataDir, name, netDir) = args
    val platform = when (kind) {
        "real" -> Approved(Platform.current())
        "dev" -> DevPlatform(Path.of(dataDir), null, name)
        else -> error("real or dev")
    }
    check(kind == "dev" || Files.isSameFile(platform.dataDir, Path.of(dataDir))) { "the app's data is in ${platform.dataDir}, not $dataDir" }
    val net = FolderNet(Path.of(netDir))
    val model = DesktopModel(platform, ModelConfig(
        finder = net.finder, advertiser = { net.advertiser() }, syncAdvertiser = { net.syncAdvertiser() }, syncBrowser = { net.syncBrowser() },
        // This machine only: nothing here may reach the internet or another machine.
        engine = EngineConfig(bindAddress = InetAddress.getLoopbackAddress(), tailcat = false),
        browserBridge = kind == "real", registerBrowsers = "browsers" in args.drop(4),
        breachFetch = { "" }, openUrl = {},
    ))
    model.start()

    fun state(): Map<String, Any?> {
        val s = model.state.value
        val shown = s.screen
        return mapOf("screen" to shown.javaClass.simpleName, "unlocked" to s.unlocked, "hasMain" to s.hasMain, "ready" to s.ready,
            "linkedTo" to s.linkedTo, "vaultName" to s.vaultName, "deviceId" to s.deviceId, "devices" to s.devices.map { it.name },
            "error" to s.error, "formError" to s.formError,
            "result" to (shown as? Screen.Result)?.let { "${it.title} ${it.hint.orEmpty()}" },
            "title" to (shown as? Screen.ShowCode)?.title, "qr" to (shown as? Screen.ShowCode)?.qr,
            "note" to (shown as? Screen.Home)?.note, "notFound" to (shown as? Screen.Home)?.notFound,
            "found" to (shown as? Screen.Home)?.found?.logins?.map(::plain),
            "agentAsk" to s.agentAsk?.logins?.map { mapOf("id" to it.id, "site" to it.site) }, "agentGrant" to (s.agentGrant != null),
            "detail" to (shown as? Screen.Detail)?.id, "held" to s.held.toList(),
            "keys" to platform.deviceKey.protection.name)
    }

    fun run(c: Map<String, Any?>): Any? {
        fun s(k: String) = c[k] as? String ?: ""
        when (s("do")) {
            "state" -> {}
            "entries" -> return model.state.value.entries.map(::plain)
            "startUnlock" -> model.startUnlock()
            "unlock" -> model.unlock(s("name"))
            "create" -> model.createVault(s("name"), twoDevices = false, oneDevice = false)
            "startScan" -> model.startScan()
            "scanned" -> model.scanned(s("qr"))
            "save" -> model.saveEntry(null, s("site"), s("username"), s("password"), s("notes"), true,
                s("totp").ifEmpty { null }?.let { totpFromSecret(it, s("site"), s("username")) }, "", null, null, null)
            "item" -> model.saveItem(null, s("kind"), s("title"), (c["fields"] as Map<*, *>).entries.associate { it.key as String to it.value as String }, s("notes"))
            "pick" -> model.filePicked(Path.of(s("file")))
            "saveFile" -> model.saveFile(null, s("label"), "")
            "exportFile" -> model.exportFile(s("id"), Path.of(s("file")))
            "get" -> model.get(s("site"))
            "openAddLocked" -> model.openAddLocked(s("site"))
            "saveLocked" -> model.saveLocked(s("site"), s("username"), s("password"))
            "setInDecoy" -> model.setInDecoy(s("id"), true)
            "answerAgent" -> model.answerAgent((c["ids"] as List<*>).map { it as String }.toSet(), 30)
            "home" -> model.done()
            "lock" -> model.lock()
            "quit" -> { model.close(); println("=" + Json.write(mapOf("ok" to true))); System.out.flush(); exitProcess(0) }
            else -> error("unknown command")
        }
        return state()
    }

    while (true) {
        val line = readlnOrNull() ?: exitProcess(0)
        val answer = try { mapOf("ok" to true, "value" to run(Json.parseObject(line))) } catch (e: Throwable) { mapOf("ok" to false, "error" to e.toString()) }
        println("=" + Json.write(answer))
        System.out.flush()
    }
}
