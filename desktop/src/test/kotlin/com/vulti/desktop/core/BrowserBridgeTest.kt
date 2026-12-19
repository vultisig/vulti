// The browser extension's path into the app: requests and frames, the bridge
// over a real Unix domain socket with a test client, the real vulti-relay
// binary in between when it has been built (target/debug), and the model's
// Fill and Save behind it.
package com.vulti.desktop.core

import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.desktop.platform.common.NativeHost
import uniffi.vulti_ffi.Credential
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserBridgeTest : LoopbackHarness() {
    private val closers = mutableListOf<AutoCloseable>()
    @AfterTest fun closeAll() = closers.reversed().forEach { try { it.close() } catch (_: Exception) {} }

    private class Fake : BrowserActions {
        val queried = mutableListOf<String>()
        val used = mutableListOf<Pair<String, String>>()
        override fun used(host: String, username: String) { used += host to username }
        val edits = mutableListOf<List<String>>()
        override fun edit(host: String, before: String, username: String, password: String, newSite: String?): Result<Boolean> {
            edits += listOfNotNull(host, before, username, password, newSite)
            return if (before == "me") Result.success(true) else Result.failure(BrowserFailure("Not saved"))
        }
        override fun query(host: String): Result<List<Credential>> {
            queried += host
            return if (host == "bank.com") Result.success(listOf(Credential("me", "pw"))) else Result.failure(BrowserFailure("Cancelled"))
        }
        override fun save(host: String, username: String, password: String) = Result.success(true)
        val codes = mutableListOf<uniffi.vulti_ffi.Totp>()
        override fun addCode(code: uniffi.vulti_ffi.Totp, host: String, username: String): Result<AddedCode> {
            // x.com has two logins: without a username the extension is asked to pick.
            if (username.isEmpty()) return Result.success(AddedCode.Pick(listOf("jpthor", "work")))
            codes += code
            return Result.success(AddedCode.Saved(username, false))
        }
    }

    /** A PNG of the QR code for [text], with a quiet zone, as a page shows one. */
    private fun qrPng(text: String): String {
        val m = QrCodes.matrix(text)
        val px = 6
        val quiet = 4
        val side = (m.size + 2 * quiet) * px
        val img = java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (y in 0 until side) for (x in 0 until side) {
            val mx = x / px - quiet
            val my = y / px - quiet
            val dark = mx in 0 until m.size && my in 0 until m.size && m[mx, my]
            img.setRGB(x, y, if (dark) 0x000000 else 0xFFFFFF)
        }
        val out = ByteArrayOutputStream()
        javax.imageio.ImageIO.write(img, "png", out)
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray())
    }

    @Test fun saveTwoFactorCode() {
        val f = Fake()
        val uri = "otpauth://totp/X:jpthor?secret=JBSWY3DPEHPK3PXP&issuer=X"
        val noise = qrPng("https://example.com/not-a-code")
        assertEquals(mapOf("ok" to false, "error" to "pick", "usernames" to listOf("jpthor", "work")),
            BrowserRequests.handle(mapOf("type" to "add-code", "host" to "x.com", "images" to listOf(qrPng(uri))), f))
        assertEquals(mapOf("ok" to true, "locked" to false, "username" to "jpthor"),
            BrowserRequests.handle(mapOf("type" to "add-code", "host" to "x.com", "username" to "jpthor", "images" to listOf(noise, qrPng(uri))), f))
        assertEquals(listOf("JBSWY3DPEHPK3PXP" to "X"), f.codes.map { it.secret to it.issuer }, "the QR holding a setup link is the one read")
        assertEquals(mapOf("ok" to true, "locked" to false, "username" to "work"),
            BrowserRequests.handle(mapOf("type" to "add-code", "host" to "x.com", "username" to "work", "text" to "jbsw y3dp ehpk 3pxp"), f))
        assertEquals("JBSWY3DPEHPK3PXP" to "x.com", f.codes.last().let { it.secret to it.issuer }, "a setup key typed in, named after the site")
        assertEquals(mapOf("ok" to false, "error" to "no-code"),
            BrowserRequests.handle(mapOf("type" to "add-code", "host" to "x.com", "images" to listOf(noise)), f))
        assertEquals(mapOf("ok" to false, "error" to "no-code"),
            BrowserRequests.handle(mapOf("type" to "add-code", "host" to "x.com", "text" to "hello"), f))
        assertEquals(2, f.codes.size)
    }

    private fun ask(input: InputStream, output: OutputStream, req: JsonObject): JsonObject? {
        NativeFrame.write(output, Json.write(req).toByteArray())
        return NativeFrame.read(input)?.let { Json.parseObject(String(it)) }
    }

    private fun socketPath(): Path = Files.createTempDirectory("vb").resolve("b.sock")

    private val uid: Long? = try { com.vulti.desktop.platform.dev.PosixAccounts().currentUid } catch (e: Throwable) { null }

    @Test fun requests() {
        val f = Fake()
        assertEquals(mapOf("ok" to true), BrowserRequests.handle(mapOf("type" to "status"), f))
        assertEquals(mapOf("ok" to false, "error" to "missing host"), BrowserRequests.handle(mapOf("type" to "query"), f))
        assertEquals(mapOf("ok" to false, "error" to "empty password"),
            BrowserRequests.handle(mapOf("type" to "save", "host" to "a.com", "password" to ""), f))
        assertEquals(mapOf("ok" to false, "error" to "unrecognised request"), BrowserRequests.handle(mapOf("type" to "x"), f))
        assertEquals(mapOf("ok" to false, "error" to "Cancelled"), BrowserRequests.handle(mapOf("type" to "query", "host" to "x.com"), f))
        val r = BrowserRequests.handle(mapOf("type" to "query", "host" to "bank.com"), f)
        assertEquals(listOf(mapOf("username" to "me", "password" to "pw")), r["credentials"])
        assertEquals(mapOf("ok" to true, "locked" to true),
            BrowserRequests.handle(mapOf("type" to "save", "host" to "a.com", "username" to "u", "password" to "p"), f))
    }

    /** The popup's search: anything typed, logins with their sites, never a code; an app without it says so. */
    @Test fun findRequest() {
        assertEquals(mapOf("ok" to false, "error" to "unrecognised request"), BrowserRequests.handle(mapOf("type" to "find", "query" to "bank"), Fake()))
        assertEquals(mapOf("ok" to false, "error" to "missing query"), BrowserRequests.handle(mapOf("type" to "find", "query" to "  "), Fake()))
        var asked = ""
        val finder = object : BrowserActions by Fake() {
            override fun find(query: String): Result<List<uniffi.vulti_ffi.FoundLogin>> {
                asked = query
                return Result.success(listOf(
                    uniffi.vulti_ffi.FoundLogin("bank.com", "me", "pw", totp = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "bank.com", "")),
                    uniffi.vulti_ffi.FoundLogin("bank.co.uk", "you", "pw2", shared = true)))
            }
        }
        val r = BrowserRequests.handle(mapOf("type" to "find", "query" to " bank "), finder)
        assertEquals("bank", asked)
        assertEquals(mapOf("ok" to true, "logins" to listOf(
            mapOf("site" to "bank.com", "username" to "me", "password" to "pw"),
            mapOf("site" to "bank.co.uk", "username" to "you", "password" to "pw2", "shared" to true))), r)
    }

    /** Generate: the app's generator; an app without one says the request is unknown. */
    @Test fun generateRequest() {
        assertEquals(mapOf("ok" to false, "error" to "unrecognised request"), BrowserRequests.handle(mapOf("type" to "generate"), Fake()))
        val gen = object : BrowserActions by Fake() { override fun generate() = "BridgeOrbitTiger482!" }
        assertEquals(mapOf("ok" to true, "password" to "BridgeOrbitTiger482!"), BrowserRequests.handle(mapOf("type" to "generate"), gen))
    }

    /** Cards (SPEC.md 6.24): locked, none; unlocked, each with its fields and never a PIN; only live items with a number. */
    @Test fun cardsRequest() {
        assertEquals(mapOf("ok" to false, "error" to "locked"), BrowserRequests.handle(mapOf("type" to "cards", "host" to "shop.com"), Fake()))
        assertEquals(mapOf("ok" to false, "error" to "missing host"), BrowserRequests.handle(mapOf("type" to "cards"), Fake()))
        fun item(title: String, fields: Map<String, String>, deleted: Boolean = false) =
            uniffi.vulti_ffi.Entry(id = title, host = "", username = "", password = "", notes = "", quick = false, createdAt = 0uL,
                updatedAt = 0uL, deleted = deleted, item = uniffi.vulti_ffi.Item("card", title, fields))
        val cards = BrowserCard.of(listOf(
            item("Visa", mapOf("cardholder" to "J P", "number" to "4111 1111 1111 1111", "expiry" to "09/29", "cvv" to "123", "pin" to "9999")),
            item("Old", mapOf("number" to "4000"), deleted = true),
            item("Empty", mapOf("cardholder" to "J P")),
        ))
        val unlocked = object : BrowserActions by Fake() { override fun cards(host: String) = Result.success(cards) }
        val reply = BrowserRequests.handle(mapOf("type" to "cards", "host" to "shop.com"), unlocked)
        assertEquals(mapOf("ok" to true, "cards" to listOf(mapOf("title" to "Visa", "holder" to "J P", "number" to "4111111111111111",
            "expiry" to "09/29", "cvv" to "123"))), reply)
    }

    /** A login the extension filled is noted for Recent; nothing comes back. */
    @Test fun usedIsNoted() {
        val f = Fake()
        assertEquals(mapOf("ok" to true), BrowserRequests.handle(mapOf("type" to "used", "host" to "bank.com", "username" to "me"), f))
        assertEquals(mapOf("ok" to false, "error" to "missing host"), BrowserRequests.handle(mapOf("type" to "used", "username" to "me"), f))
        assertEquals(listOf("bank.com" to "me"), f.used)
    }

    /** Edit names the login by its username before; without a new one the username stays. */
    @Test fun editRequest() {
        val f = Fake()
        assertEquals(mapOf("ok" to true, "locked" to true), BrowserRequests.handle(
            mapOf("type" to "edit", "host" to "bank.com", "username" to "me", "new_username" to "me2", "password" to "p2"), f))
        assertEquals(mapOf("ok" to false, "error" to "Not saved"), BrowserRequests.handle(
            mapOf("type" to "edit", "host" to "bank.com", "username" to "you", "password" to "p3"), f))
        assertEquals(mapOf("ok" to false, "error" to "empty password"), BrowserRequests.handle(
            mapOf("type" to "edit", "host" to "bank.com", "username" to "me", "password" to ""), f))
        assertEquals(listOf(listOf("bank.com", "me", "me2", "p2"), listOf("bank.com", "you", "you", "p3")), f.edits)
        // A new site: passed on, and named in the answer so the extension knows it was taken.
        assertEquals(mapOf("ok" to true, "locked" to true, "site" to "bank.com.au"), BrowserRequests.handle(
            mapOf("type" to "edit", "host" to "bank.com", "username" to "me", "password" to "p2", "new_host" to " Bank.com.au "), f))
        assertEquals(listOf("bank.com", "me", "me", "p2", "Bank.com.au"), f.edits.last())
    }

    /** A login with 2FA carries its current code and seconds left, never the secret (RFC 6238 vector, T = 59). */
    @Test fun queryCarriesTheCurrentCode() {
        val totp = uniffi.vulti_ffi.Totp("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "", "", 8u, 30u, uniffi.vulti_ffi.TotpAlgorithm.SHA1)
        val c = BrowserRequests.credential(Credential("me", "pw", totp), nowMs = 59_000)
        assertEquals(mapOf("username" to "me", "password" to "pw", "totp" to mapOf("code" to "94287082", "remaining" to 1)), c)
    }

    /** A member's shared login whose code the owner keeps (SPEC.md 6.30): ownerCode, then code-ask and its status. */
    @Test fun memberCodeAsk() {
        val marker = uniffi.vulti_ffi.Totp("", "", "", 6u, 30u, uniffi.vulti_ffi.TotpAlgorithm.SHA1, 0u, true)
        assertEquals(mapOf("username" to "me", "password" to "pw", "ownerCode" to true),
            BrowserRequests.credential(Credential("me", "pw", marker)))
        assertEquals(mapOf("ok" to false, "error" to "unrecognised request"),
            BrowserRequests.handle(mapOf("type" to "code-ask", "host" to "a.com", "username" to "me"), Fake()))
        val now = System.currentTimeMillis()
        var answer = com.vulti.engine.MyAsk("ask-1", "a.com", "me", now)
        val asks = object : BrowserActions by Fake() {
            override fun codeAsk(host: String, username: String) = Result.success("ask-1")
            override fun codeAskStatus(id: String) = answer.takeIf { id == "ask-1" }
        }
        assertEquals(mapOf("ok" to true, "id" to "ask-1"), BrowserRequests.handle(mapOf("type" to "code-ask", "host" to "a.com", "username" to "me"), asks))
        assertEquals(mapOf("ok" to true, "state" to "asking"), BrowserRequests.handle(mapOf("type" to "code-ask-status", "id" to "ask-1"), asks))
        answer = answer.copy(state = com.vulti.engine.MyAsk.State.GIVEN, code = "123456", untilSec = now / 1000 + 20)
        val given = BrowserRequests.handle(mapOf("type" to "code-ask-status", "id" to "ask-1"), asks)
        assertEquals("given", given["state"]); assertEquals("123456", given["code"]); assertTrue((given["remaining"] as Int) in 19..20)
        answer = answer.copy(untilSec = now / 1000 - 1)
        assertEquals(mapOf("ok" to true, "state" to "ended"), BrowserRequests.handle(mapOf("type" to "code-ask-status", "id" to "ask-1"), asks))
        answer = answer.copy(state = com.vulti.engine.MyAsk.State.DECLINED)
        assertEquals(mapOf("ok" to true, "state" to "declined"), BrowserRequests.handle(mapOf("type" to "code-ask-status", "id" to "ask-1"), asks))
        assertEquals(mapOf("ok" to true, "state" to "ended"), BrowserRequests.handle(mapOf("type" to "code-ask-status", "id" to "other"), asks))
    }

    @Test fun frames() {
        val out = ByteArrayOutputStream()
        NativeFrame.write(out, "{}".toByteArray())
        val bytes = out.toByteArray()
        assertEquals(6, bytes.size)
        assertEquals("{}", String(NativeFrame.read(ByteArrayInputStream(bytes))!!))
        // Over 1 MiB: refused, the stream ends.
        val big = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.nativeOrder()).putInt(NativeFrame.MAX + 1).array()
        assertNull(NativeFrame.read(ByteArrayInputStream(big)))
        assertNull(NativeFrame.read(ByteArrayInputStream(ByteArray(2))))
    }

    @Test fun overARealSocket() {
        val path = socketPath()
        val bridge = BrowserBridge(path, PeerCheck(uid, null), Fake()).also { closers += it }
        bridge.start()
        if (Fs.posix) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path.parent)))
        }
        LocalSocket.connect(path).use { ch ->
            val i = Channels.newInputStream(ch); val o = Channels.newOutputStream(ch)
            assertEquals(mapOf("ok" to true), ask(i, o, mapOf("type" to "status")))
            assertEquals(true, ask(i, o, mapOf("type" to "query", "host" to "bank.com"))!!["ok"])
            // Not JSON: answered, and the connection stays.
            NativeFrame.write(o, "nope".toByteArray())
            assertEquals("unrecognised request", Json.parseObject(String(NativeFrame.read(i)!!))["error"])
            assertEquals(mapOf("ok" to true), ask(i, o, mapOf("type" to "status")))
        }
        bridge.close()
        assertTrue(!Files.exists(path), "socket file removed")
    }

    @Test fun onlyARelayABrowserStartedCountsAsTheBrowser() {
        val proc = Files.createTempDirectory("proc")
        val bin = Files.createTempDirectory("bin")
        fun process(pid: Long, comm: String, parent: Long, exe: String) {
            val dir = Files.createDirectories(proc.resolve("$pid"))
            Files.writeString(dir.resolve("stat"), "$pid ($comm) S $parent $pid $pid 0 -1 4194304")
            Files.createSymbolicLink(dir.resolve("exe"), Files.createDirectories(bin.resolve("$pid")).resolve(exe).also { Files.createFile(it) })
        }
        process(50, "chrome", 1, "chrome")
        process(60, "python3", 1, "python3")
        process(70, "my (odd) shell", 1, "firefox")
        process(100, "vulti-relay", 50, "vulti-relay")
        process(101, "vulti-relay", 60, "vulti-relay")
        process(102, "vulti relay) S 50", 70, "vulti-relay")
        val root: (java.nio.file.Path) -> Int? = { 0 }
        assertTrue(BrowserParent.startedByBrowser(100, proc, root), "started by Chrome")
        assertTrue(!BrowserParent.startedByBrowser(101, proc, root), "started by an interpreter")
        assertTrue(BrowserParent.startedByBrowser(102, proc, root), "a name with brackets and spaces is not read as the parent")
        assertTrue(!BrowserParent.startedByBrowser(100, proc) { 1000 }, "a program named chrome that the user owns is not a browser")
        assertTrue(!BrowserParent.startedByBrowser(999, proc, root), "no such process")
    }

    @Test fun anotherAccountIsRefused() {
        if (uid == null) return
        val path = socketPath()
        BrowserBridge(path, PeerCheck(uid + 1, null), Fake()).also { closers += it }.start()
        LocalSocket.connect(path).use { ch ->
            val i = Channels.newInputStream(ch); val o = Channels.newOutputStream(ch)
            val reply = try { ask(i, o, mapOf("type" to "status")) } catch (e: java.io.IOException) { null }
            assertNull(reply, "closed unanswered")
        }
    }

    /** The real relay: Chrome's side on its stdin and stdout, the app's socket on the other. */
    @Test fun throughTheRealRelay() = throughRelay("chrome-extension://${DesktopModel.EXTENSION_ID}/")

    /** Chrome on Windows adds the calling window's handle. */
    @Test fun throughTheRealRelayAsChromeOnWindows() = throughRelay("chrome-extension://${DesktopModel.EXTENSION_ID}/", "--parent-window=0")

    /**
     * Firefox starts the host with the manifest's path and the add-on id
     * (MDN Native messaging) instead of an origin. The relay ignores both:
     * which extension may start it is the browser's check, from the manifest
     * (allowed_origins / allowed_extensions, NativeHostTest).
     */
    @Test fun throughTheRealRelayAsFirefox() =
        throughRelay("/home/ann/.mozilla/native-messaging-hosts/com.vulti.host.json", NativeHost.FIREFOX_EXTENSION_ID)

    private fun throughRelay(vararg args: String) {
        val relay = System.getProperty("vulti.relay")?.let { Path.of(it) }?.takeIf { Files.isExecutable(it) } ?: return
        val path = socketPath()
        val f = Fake()
        BrowserBridge(path, PeerCheck(uid, null), f).also { closers += it }.start()
        val p = ProcessBuilder(listOf(relay.toString()) + args)
            .apply { environment()["VULTI_BROWSER_SOCKET"] = path.toString() }
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        closers += AutoCloseable { p.destroyForcibly() }
        assertEquals(mapOf("ok" to true), ask(p.inputStream, p.outputStream, mapOf("type" to "status")))
        val r = ask(p.inputStream, p.outputStream, mapOf("type" to "query", "host" to "bank.com"))!!
        assertEquals(listOf(mapOf("username" to "me", "password" to "pw")), r["credentials"])
        assertEquals(listOf("bank.com"), f.queried)
        p.outputStream.close() // the browser went away: the relay ends
        assertTrue(p.waitFor(10, TimeUnit.SECONDS), "relay exited")
    }

    /** Fill and Save as the model answers them, over the socket. */
    @Test fun modelFillAndSave() {
        val d = Desk(net, browser = true).also { desks += it }
        val path = d.platform.browserSocket
        // Connecting, not Files.exists: Windows does not always report an AF_UNIX socket file.
        assertTrue(eventually { try { LocalSocket.connect(path).close(); true } catch (e: Exception) { false } }, "socket up")
        fun request(req: JsonObject): JsonObject = LocalSocket.connect(path).use { ch ->
            ask(Channels.newInputStream(ch), Channels.newOutputStream(ch), req)!!
        }
        // No vault: Fill and Save say so.
        assertEquals("No vault", request(mapOf("type" to "query", "host" to "a.com"))["error"])
        assertEquals("No vault", request(mapOf("type" to "save", "host" to "a.com", "username" to "u", "password" to "p"))["error"])

        newVault(d)

        // Save while unlocked: the + form prefilled, in front; Save answers locked=false.
        val raised = d.state.raise
        val unlockedSave = CompletableFuture<JsonObject>()
        thread { unlockedSave.complete(request(mapOf("type" to "save", "host" to "shop.com", "username" to "me", "password" to "s1"))) }
        val form = d.screen<Screen.Edit>("browser form") { it.fromBrowser }
        assertEquals("shop.com" to "s1", form.site to form.password)
        assertTrue(d.state.raise > raised, "window raised")
        d.model.saveEntry(null, form.site, form.username, form.password, "", true, null)
        assertEquals(mapOf("ok" to true, "locked" to false), unlockedSave.get(10, TimeUnit.SECONDS))

        // Generate: the forms' generator, no user check.
        val generated = request(mapOf("type" to "generate"))
        assertEquals(true, generated["ok"])
        assertTrue((generated["password"] as String).length >= 12, "a password")

        // Edit while unlocked: one user check, then that login changes; no form.
        val checks = d.platform.userCheck.asked.size
        assertEquals(mapOf("ok" to true, "locked" to false),
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "me", "password" to "s1b")))
        assertEquals("Save shop.com", d.platform.userCheck.asked.drop(checks).single())
        assertTrue(eventually { d.state.entries.any { it.host == "shop.com" && it.username == "me" && it.password == "s1b" } }, "edited")
        assertEquals("This login is no longer in the vault.",
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "nobody", "password" to "x"))["error"])
        // Edit with a new site: the login moves to it, and back.
        assertEquals(mapOf("ok" to true, "locked" to false, "site" to "shop.example"),
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "me", "password" to "s1b", "new_host" to "shop.example")))
        assertTrue(eventually { d.state.entries.any { it.host == "shop.example" && it.username == "me" } }, "moved")
        assertEquals(mapOf("ok" to true, "locked" to false, "site" to "shop.com"),
            request(mapOf("type" to "edit", "host" to "shop.example", "username" to "me", "password" to "s1b", "new_host" to "shop.com")))
        assertTrue(eventually { d.state.entries.any { it.host == "shop.com" && it.username == "me" } }, "moved back")
        d.lock()

        // Fill, locked: one user check for the site, then its login.
        val asked = d.platform.userCheck.asked.size
        val fill = request(mapOf("type" to "query", "host" to "shop.com"))
        assertEquals(listOf(mapOf("username" to "me", "password" to "s1b", "recent" to true)), fill["credentials"])
        assertEquals("Get shop.com", d.platform.userCheck.asked.drop(asked).single())
        // Another site's logins never come back for this one.
        assertEquals(emptyList<Any>(), request(mapOf("type" to "query", "host" to "other.com"))["credentials"])
        // The user says no: nothing.
        d.platform.userCheck.answer = { false }
        assertEquals("Cancelled", request(mapOf("type" to "query", "host" to "shop.com"))["error"])
        d.platform.userCheck.answer = { true }

        // Edit while locked: one user check, then a locked Edit; Get finds the change here at once.
        assertEquals(mapOf("ok" to true, "locked" to true),
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "me", "new_username" to "me2", "password" to "s1c")))
        assertEquals(listOf(mapOf("username" to "me2", "password" to "s1c")), request(mapOf("type" to "query", "host" to "shop.com"))["credentials"])
        assertEquals("This login is no longer saved for this site.",
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "me", "password" to "x"))["error"])
        // A new site while locked: refused, nothing changes.
        assertEquals("Unlock Vulti to change a login's site.",
            request(mapOf("type" to "edit", "host" to "shop.com", "username" to "me2", "password" to "s1c", "new_host" to "shop.example"))["error"])

        // Save while locked: the locked Add form; Save answers locked=true.
        val lockedSave = CompletableFuture<JsonObject>()
        thread { lockedSave.complete(request(mapOf("type" to "save", "host" to "new.com", "username" to "n", "password" to "s2"))) }
        val add = d.screen<Screen.AddLocked>("locked browser form") { it.fromBrowser }
        d.model.saveLocked(add.site, add.username, add.password)
        assertEquals(mapOf("ok" to true, "locked" to true), lockedSave.get(10, TimeUnit.SECONDS))

        // Closing the form: "Not saved".
        val closedSave = CompletableFuture<JsonObject>()
        d.model.done(); d.screen<Screen.Home>("home")
        thread { closedSave.complete(request(mapOf("type" to "save", "host" to "x.com", "username" to "n", "password" to "s3"))) }
        d.screen<Screen.AddLocked>("form again") { it.fromBrowser }
        d.model.back()
        assertEquals(mapOf("ok" to false, "error" to "Not saved"), closedSave.get(10, TimeUnit.SECONDS))
    }
}
