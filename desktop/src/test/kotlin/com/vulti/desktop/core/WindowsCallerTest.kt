// Who may ask for an agent's fill on Windows (WindowsCaller.kt, docs/AUDIT.md
// V-01): the rule against made-up processes on every system, a program that
// is not a browser against the real relay, and, on GitHub's Windows runner,
// real browsers starting the real relay.
package com.vulti.desktop.core

import com.vulti.desktop.platform.common.NativeHost
import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Timeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// On its own thread: a Windows call that never returns would otherwise hold the whole run.
@Timeout(value = 3, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WindowsCallerTest {
    private val closers = mutableListOf<AutoCloseable>()
    @AfterTest fun closeAll() = closers.reversed().forEach { try { it.close() } catch (_: Exception) {} }

    /** An armed change: any `agent-fill` that reaches it gets its passwords. */
    private class Armed : BrowserActions {
        val asked = CompletableFuture<String>()
        override fun query(host: String) = Result.failure<List<uniffi.vulti_ffi.Credential>>(BrowserFailure("no"))
        override fun save(host: String, username: String, password: String, url: String) = Result.failure<Boolean>(BrowserFailure("no"))
        override fun agentFill(host: String): AgentFill {
            asked.complete(host)
            return AgentFill("r", "change", "me", "old-password", "new-password", "123456")
        }
    }

    private val fillRequest = mapOf("type" to "agent-fill", "host" to "shop.example")
    private val uid: Long? = try { com.vulti.desktop.platform.dev.PosixAccounts().currentUid } catch (e: Throwable) { null }
    private val relay: Path? = System.getProperty("vulti.relay")?.let { Path.of(it) }?.takeIf { Files.isExecutable(it) }

    private fun bridge(check: PeerCheck, actions: BrowserActions): Path {
        val path = Files.createTempDirectory("vb").resolve("b.sock")
        BrowserBridge(path, check, actions).also { closers += it }.start()
        return path
    }

    private val root = Files.createTempDirectory("win").toRealPath()
    private fun program(path: String): Path = root.resolve(path).also {
        Files.createDirectories(it.parent)
        if (!Files.exists(it)) Files.createFile(it)
    }

    private inner class Fake(val images: Map<Long, Path>, val stdin: Map<Long, Long>) : WindowsProcesses {
        override fun image(pid: Long) = images[pid]
        override fun stdinCreator(pid: Long) = stdin[pid]
        override fun programFolders() = listOf(root.resolve("Program Files"), root.resolve("Program Files (x86)"))
    }

    @Test fun onlyTheBundledRelayMayConnect() {
        val ours = program("Local/Programs/Vulti/vulti-relay.exe")
        val check = PeerCheck(null, ours, Fake(mapOf(1L to ours, 2L to program("tools/python.exe"), 3L to program("tools/vulti-relay.exe")), emptyMap()))
        assertTrue(check.allows(PeerInfo(1, null)))
        assertFalse(check.allows(PeerInfo(2, null)), "another program")
        assertFalse(check.allows(PeerInfo(3, null)), "another program with the relay's name")
        assertFalse(check.allows(PeerInfo(9, null)), "a process Windows says nothing about")
        assertFalse(check.allows(PeerInfo(null, null)), "a caller Windows does not name")
    }

    @Test fun onlyABrowsersRelayGetsAFill() {
        val ours = program("Local/Programs/Vulti/vulti-relay.exe")
        val makers = mapOf(
            10L to program("Program Files/Google/Chrome/Application/chrome.exe"),
            11L to program("Program Files (x86)/Microsoft/Edge/Application/msedge.exe"),
            12L to program("Program Files/Mozilla Firefox/firefox.exe"),
            13L to program("Program Files/BraveSoftware/Brave-Browser/Application/brave.exe"),
            20L to program("Program Files/PowerShell/7/pwsh.exe"),
            21L to program("Local/Temp/chrome.exe"),
            22L to program("Program Files Too/chrome.exe"),
        )
        // Relay 100 + n reads a pipe that process n made.
        val check = PeerCheck(null, ours, Fake(makers + makers.keys.associate { 100 + it to ours } + (199L to ours) + (198L to ours),
            makers.keys.associateBy { 100 + it } + (198L to 98L)))
        for (n in 110L..113L) assertTrue(check.fromBrowser(PeerInfo(n, null)), "${makers[n - 100]}")
        assertFalse(check.fromBrowser(PeerInfo(120, null)), "a shell")
        assertFalse(check.fromBrowser(PeerInfo(121, null)), "a program named chrome.exe that the user could have put there")
        assertFalse(check.fromBrowser(PeerInfo(122, null)), "a folder that only starts like Program Files")
        assertFalse(check.fromBrowser(PeerInfo(198, null)), "the pipe's maker is gone")
        assertFalse(check.fromBrowser(PeerInfo(199, null)), "stdin is no pipe")
        assertFalse(check.fromBrowser(PeerInfo(null, null)), "a caller Windows does not name")
    }

    @Test fun aLookupThatFailsRefuses() {
        val ours = program("Local/Programs/Vulti/vulti-relay.exe")
        val broken = object : WindowsProcesses {
            override fun image(pid: Long): Path? = throw IllegalStateException()
            override fun stdinCreator(pid: Long): Long? = throw IllegalStateException()
            override fun programFolders(): List<Path> = throw IllegalStateException()
        }
        assertFalse(PeerCheck(null, ours, broken).allows(PeerInfo(1, null)))
        assertFalse(PeerCheck(null, ours, broken).fromBrowser(PeerInfo(1, null)))
    }

    // ---- The real system (Windows and Linux) ----

    /** This test is not the relay: closed unanswered, whatever it asks. */
    @Test fun aProgramThatConnectsItselfIsRefused() {
        if (relay == null || LocalSocket.isMac) return
        val armed = Armed()
        LocalSocket.connect(bridge(PeerCheck(uid, relay), armed)).use { ch ->
            val reply = try {
                NativeFrame.write(Channels.newOutputStream(ch), Json.write(fillRequest).toByteArray())
                NativeFrame.read(Channels.newInputStream(ch))
            } catch (e: java.io.IOException) { null }
            assertNull(reply, "closed unanswered")
        }
        assertFalse(armed.asked.isDone)
    }

    /** V-01 itself: a program that is not a browser starts the real relay and asks. It gets no fill and the change stays armed. */
    @Test fun aProgramThatStartsTheRelayGetsNoFill() {
        if (relay == null || LocalSocket.isMac) return
        val armed = Armed()
        // What Windows answered the bridge. Asked there only: once the relay waits for its next frame, the question waits with it.
        val makers = java.util.concurrent.LinkedBlockingQueue<Long>()
        val windows = if (!LocalSocket.isWindows) null else object : WindowsProcesses by WinProcesses {
            override fun stdinCreator(pid: Long) = WinProcesses.stdinCreator(pid).also { makers.add(it ?: -1) }
        }
        val path = bridge(PeerCheck(uid, relay, windows), armed)
        val p = ProcessBuilder(relay.toString(), "chrome-extension://${DesktopModel.EXTENSION_ID}/")
            .apply { environment()["VULTI_BROWSER_SOCKET"] = path.toString() }
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        closers += AutoCloseable { p.destroyForcibly() }
        fun ask(req: JsonObject): JsonObject {
            NativeFrame.write(p.outputStream, Json.write(req).toByteArray())
            return Json.parseObject(String(NativeFrame.read(p.inputStream)!!))
        }
        assertEquals(mapOf("ok" to true), ask(mapOf("type" to "status")), "the relay itself is let in")
        val reply = ask(fillRequest)
        assertEquals(true, reply["ok"])
        assertNull(reply["fill"])
        assertFalse(armed.asked.isDone, "still armed")
        if (LocalSocket.isWindows) {
            assertEquals(ProcessHandle.current().pid(), makers.poll(), "Windows names this test as the pipe's maker")
        }
    }

    /**
     * The pipe's maker is gone while another process still writes to the pipe: a browser could have
     * the maker's process id by now, so Windows' answer must not be taken. A pipeline's shell makes
     * the pipe; it is ended before the pipeline's other half sends the request.
     */
    @Test fun aMakerThatIsGoneIsNotNamed() {
        if (relay == null || !LocalSocket.isWindows) return
        val answers = java.util.concurrent.LinkedBlockingQueue<Long>()
        val windows = object : WindowsProcesses by WinProcesses {
            override fun stdinCreator(pid: Long) = WinProcesses.stdinCreator(pid).also { answers.add(it ?: -1) }
        }
        val armed = Armed()
        val path = bridge(PeerCheck(null, relay, windows), armed)
        val dir = Files.createTempDirectory("maker")
        val frame = ByteArrayOutputStream().also { NativeFrame.write(it, Json.write(fillRequest).toByteArray()) }.toByteArray()
        Files.write(dir.resolve("frame.bin"), frame)
        val reply = dir.resolve("reply.bin")
        val script = Files.writeString(dir.resolve("run.cmd"),
            "@(ping -n 8 127.0.0.1 >nul & type \"${dir.resolve("frame.bin")}\") | \"$relay\" x\r\n")
        val shell = ProcessBuilder("cmd", "/d", "/c", script.toString()).apply { environment()["VULTI_BROWSER_SOCKET"] = path.toString() }
            .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(reply.toFile()).start()
        val up = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        fun relayUp() = shell.descendants().anyMatch { it.info().command().orElse("").endsWith("vulti-relay.exe") }
        while (!relayUp()) { check(System.nanoTime() < up) { "the relay did not start" }; Thread.sleep(50) }
        val rest = shell.descendants().toList()
        closers += AutoCloseable { rest.forEach { it.destroyForcibly() } }
        shell.destroyForcibly().waitFor()
        assertEquals(-1L, answers.poll(30, TimeUnit.SECONDS), "a maker that is gone is not named")
        val wait = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (Files.size(reply) == 0L && System.nanoTime() < wait) Thread.sleep(50)
        assertEquals(mapOf("ok" to true, "fill" to null), Json.parseObject(String(NativeFrame.read(Files.newInputStream(reply))!!)))
        assertFalse(armed.asked.isDone, "still armed")
    }

    // ---- Real browsers, on GitHub's Windows runner only: it registers a native host for this account ----

    @Test fun firefoxGetsTheFill() = throughABrowser("GECKOWEBDRIVER", "geckodriver.exe", NativeHost.windowsFirefox.registryKey,
        { NativeHost.firefoxManifest(it, NativeHost.FIREFOX_EXTENSION_ID) }) { driver, _ ->
        val session = driver("POST", "/session", capabilities("moz:firefoxOptions", mapOf("args" to listOf("-headless"))))
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { z ->
            for ((name, text) in listOf("background.js" to ASK, "manifest.json" to Json.write(mapOf("manifest_version" to 2L, "name" to "t", "version" to "1",
                "permissions" to listOf("nativeMessaging"), "background" to mapOf("scripts" to listOf("background.js")),
                "browser_specific_settings" to mapOf("gecko" to mapOf("id" to NativeHost.FIREFOX_EXTENSION_ID)))))) {
                z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray())
            }
        }
        driver("POST", "/session/$session/moz/addon/install", mapOf("addon" to Base64.getEncoder().encodeToString(zip.toByteArray()), "temporary" to true))
        session
    }

    /** Edge stands for the Chromium browsers: Chrome itself no longer loads an unpacked extension from its command line. */
    @Test fun edgeGetsTheFill() = throughABrowser("EDGEWEBDRIVER", "msedgedriver.exe", NativeHost.windowsBrowsers.first { it.name == "Edge" }.registryKey,
        { NativeHost.manifest(it, DesktopModel.EXTENSION_ID) }) { driver, dir ->
        val key = Json.parseObject(Files.readString(Path.of("../extension/manifest.json")))["key"]
        val ext = Files.createDirectories(dir.resolve("ext"))
        Files.writeString(ext.resolve("background.js"), ASK)
        Files.writeString(ext.resolve("manifest.json"), Json.write(mapOf("manifest_version" to 3L, "name" to "t", "version" to "1", "key" to key,
            "permissions" to listOf("nativeMessaging"), "background" to mapOf("service_worker" to "background.js"))))
        driver("POST", "/session", capabilities("ms:edgeOptions", mapOf("args" to listOf("--load-extension=$ext", "--headless=new", "--no-first-run"))))
    }

    private fun capabilities(options: String, value: JsonObject) = mapOf("capabilities" to mapOf("alwaysMatch" to mapOf(options to value)))

    private fun throughABrowser(driverFolder: String, driverName: String, registryKey: String, manifest: (String) -> String,
                                start: ((String, String, JsonObject?) -> String?, Path) -> String?) {
        if (!LocalSocket.isWindows || System.getenv("GITHUB_ACTIONS") != "true") return
        val driver = Path.of(System.getenv(driverFolder), driverName)
        val armed = Armed()
        val path = bridge(PeerCheck(null, relay!!), armed)
        val dir = Files.createTempDirectory("browser")
        val file = Files.writeString(dir.resolve("host.json"), manifest(relay.toString()))
        fun reg(vararg args: String) = assertEquals(0, ProcessBuilder("reg", *args).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(), "reg ${args.first()}")
        reg("add", "HKCU\\$registryKey", "/ve", "/d", file.toString(), "/f")
        closers += AutoCloseable { reg("delete", "HKCU\\$registryKey", "/f") }
        val port = ServerSocket(0).use { it.localPort }
        val p = ProcessBuilder(driver.toString(), "--port=$port").apply { environment()["VULTI_BROWSER_SOCKET"] = path.toString() }
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        closers += AutoCloseable { p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() }
        val http = HttpClient.newHttpClient()
        /** One WebDriver call: its sessionId, if it answers with one. */
        fun call(method: String, at: String, body: JsonObject?): String? {
            val r = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$at")).header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofSeconds(90))
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(Json.write(it)) } ?: HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString())
            assertEquals(200, r.statusCode(), "$method $at: ${r.body()}")
            return (Json.parseObject(r.body())["value"] as? Map<*, *>)?.get("sessionId") as? String
        }
        val up = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (runCatching { call("GET", "/status", null) }.isFailure) {
            check(System.nanoTime() < up) { "$driverName did not start" }
            Thread.sleep(200)
        }
        val session = start(::call, dir)
        assertEquals("shop.example", armed.asked.get(60, TimeUnit.SECONDS), "the browser's extension reached the armed change")
        call("DELETE", "/session/$session", null)
    }

    private companion object {
        /** An extension's background script that asks for a fill, as extension/background.js does. */
        const val ASK = """chrome.runtime.sendNativeMessage("com.vulti.host", {type: "agent-fill", host: "shop.example"}, () => void chrome.runtime.lastError);"""
    }
}
