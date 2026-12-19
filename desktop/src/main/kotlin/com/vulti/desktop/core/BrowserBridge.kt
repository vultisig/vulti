// The browser extension's requests (docs/SPEC.md 8.4), relayed by the bundled
// vulti-relay over the Unix domain socket Platform.browserSocket. Frames are
// the browser's: a 4-byte length in native byte order, then UTF-8 JSON, at
// most 1 MiB. Like apple/Shared/Core/BrowserBridge.swift:
//   {"type":"status"}                                  -> {"ok":true}
//   {"type":"query","host":H}                          -> {"ok":true,"credentials":[{username,password,totp?}]}
//     totp: {"code","remaining"}, the current one-time code and its seconds
//     left; the secret itself never leaves the app
//   {"type":"find","query":Q}                          -> {"ok":true,"logins":[{site,username,password,shared?}]}
//     the popup's search field: the locked home's Get for anything typed
//     ("github", "bank.com"), one user check. Logins only, never codes; the
//     popup shows them with Copy and never fills them into the page
//   {"type":"save","host":H,"username":U,"password":P} -> {"ok":true,"locked":Bool}
//   {"type":"add-code","host":H,"username":U,"images":["<b64 PNG>",...],"text":T} -> {"ok":true,"locked":Bool,"username":U}
//   {"type":"agent-fill","host":H}                     -> {"ok":true,"fill":{rotation,form,username,current,new,code?}|null}
//     only while an agent rotation is armed for H's site (AgentRotations.kt, SPEC.md 6.22);
//     the relay does not start the app for it
//   {"type":"agent-filled","rotation":R,"filled":{username,current_password,new_password_fields,code}} -> {"ok":true}
//   {"type":"code-ask","host":H,"username":U}         -> {"ok":true,"id":I}  (a member's shared login whose code the owner keeps, SPEC.md 6.30)
//   {"type":"code-ask-status","id":I}                  -> {"ok":true,"state":"asking"|"given"|"declined"|"ended","code"?,"remaining"?}
//     Save 2FA code: the first QR (or `text`) holding a setup code goes on
//     H's login (U, or the only one) after one user check, like an edit;
//     {"ok":false,"error":"no-code"} when none reads,
//     {"ok":false,"error":"pick","usernames":[...]} when H has several and U is empty
//   errors                                             -> {"ok":false,"error":"..."}
// One thread per connection; each request is answered before the next is read.
package com.vulti.desktop.core

import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import com.vulti.engine.siteToHost
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpCode
import uniffi.vulti_ffi.totpFromSecret
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/** A request the app refused, with the line the extension shows. */
class BrowserFailure(message: String) : Exception(message)

/** What the app does for each request. Both block until there is an answer. */
interface BrowserActions {
    /** The Get flow for exactly [host]: one user check, one lookup, never a name lookup. Empty: none found. */
    fun query(host: String): Result<List<Credential>>
    /** The popup's search: the locked home's Get for [query], logins only, one user check. Empty: none found. */
    fun find(query: String): Result<List<FoundLogin>> = Result.failure(BrowserFailure("unrecognised request"))
    /** The Add form prefilled; the answer comes when the user saves or closes it. True: a locked save. */
    fun save(host: String, username: String, password: String): Result<Boolean>
    /** A login the extension got and filled: noted for Recent, as a Copy from a locked Get is. */
    fun used(host: String, username: String) {}
    /** A new password, as the forms' Generate makes it. Null: none. */
    fun generate(): String? = null
    /**
     * The login on [host] named [before] gets [username] and [password], after one user check. True: a locked Edit.
     * [newSite]: the login's new site, when the Edit form changed it (unlocked only); null keeps it.
     */
    fun edit(host: String, before: String, username: String, password: String, newSite: String? = null): Result<Boolean> =
        Result.failure(BrowserFailure("unrecognised request"))
    /** Save 2FA code: [code] read from the page goes to "Add code to" (locked: after the next unlock). True: it waits. */
    fun addCode(code: Totp, host: String, username: String): Result<AddedCode> = Result.failure(BrowserFailure("unrecognised request"))
    /** Fill a card (SPEC.md 6.24): the open vault's cards after one user check. Locked: a failure ("locked"). */
    fun cards(host: String): Result<List<BrowserCard>> = Result.failure(BrowserFailure("locked"))
    /** A member asks the owner's devices for this login's code (SPEC.md 6.30): the ask's id. */
    fun codeAsk(host: String, username: String): Result<String> = Result.failure(BrowserFailure("unrecognised request"))
    /** A member's ask and its answer now, or null. */
    fun codeAskStatus(id: String): com.vulti.engine.MyAsk? = null
    /** A page on [host] has a password form: the agent's armed rotation for that site, once (SPEC.md 6.22). */
    fun agentFill(host: String): AgentFill? = null
    /** What the extension filled for an agent's rotation. */
    fun agentFilled(rotation: String, report: AgentFillReport) {}
}

/** A card for the extension to fill (SPEC.md 6.24): never its PIN. */
data class BrowserCard(val title: String, val holder: String, val number: String, val expiry: String, val cvv: String) {
    val json: Map<String, Any> get() = mapOf("title" to title, "holder" to holder, "number" to number, "expiry" to expiry, "cvv" to cvv)

    companion object {
        /** The live card items of an open vault that have a number. */
        fun of(entries: List<uniffi.vulti_ffi.Entry>): List<BrowserCard> = entries.mapNotNull { e ->
            val i = e.item
            if (e.deleted || i == null || i.kind != "card") return@mapNotNull null
            val number = i.fields["number"].orEmpty().filter(Char::isDigit)
            if (number.isEmpty()) null
            else BrowserCard(uniffi.vulti_ffi.itemTitle(i), i.fields["cardholder"].orEmpty(), number, i.fields["expiry"].orEmpty(), i.fields["cvv"].orEmpty())
        }
    }
}

/** Save 2FA code: a site's two-factor setup, from pictures of its QR code or its setup key typed in. */
/** Save 2FA code's outcome: saved on that login, or the site has several and the extension asks which. */
sealed class AddedCode {
    data class Saved(val username: String, val locked: Boolean) : AddedCode()
    data class Pick(val usernames: List<String>) : AddedCode()
}

object SetupCode {
    /** [text] when given (an otpauth:// link, or a base32 setup key named after [host]), else the first QR in [images] holding an otpauth:// link. */
    fun find(images: List<ByteArray>, text: String, host: String): Totp? {
        val t = text.trim()
        if (t.isNotEmpty()) return parse(t, host)
        for (image in images) {
            val read = try {
                javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(image))?.let { QrCodes.decode(it) }
            } catch (e: Exception) { null } ?: continue
            if (read.lowercase().startsWith("otpauth://")) runCatching { parseOtpauth(read) }.getOrNull()?.let { return it }
        }
        return null
    }

    fun parse(t: String, host: String): Totp? {
        if (t.lowercase().startsWith("otpauth://")) return runCatching { parseOtpauth(t) }.getOrNull()
        val key = t.filter { !it.isWhitespace() && it != '-' }.uppercase()
        if (key.length !in 16..256) return null
        return runCatching { totpFromSecret(key, siteToHost(host) ?: host, "") }.getOrNull()
    }
}

object BrowserRequests {
    /** One login for the extension: with its current one-time code, if it has one. */
    /** A login the popup's search found: its site, username and password; never a code. */
    fun found(f: FoundLogin): JsonObject =
        mapOf("site" to f.site, "username" to f.username, "password" to f.password).let { if (f.shared) it + ("shared" to true) else it }

    fun credential(c: Credential, nowMs: Long = System.currentTimeMillis()): JsonObject =
        // Used lately on a device of the vault: the chooser lists it under Recent.
        login(c, nowMs).let { if (c.recent) it + ("recent" to true) else it }

    private fun login(c: Credential, nowMs: Long): JsonObject {
        // Needs two devices (SPEC.md 6.23): the Get sent this piece on; the popup says the code is ready there.
        if ((c.totp?.piece?.toInt() ?: 0) != 0) return mapOf("username" to c.username, "password" to c.password, "codeElsewhere" to true)
        // A member's shared login: the owner keeps its code; the popup can ask for it (SPEC.md 6.30).
        if (c.totp?.let { it.secret.isEmpty() && it.piece.toInt() == 0 } == true)
            return mapOf("username" to c.username, "password" to c.password, "ownerCode" to true)
        val code = c.totp?.let { runCatching { totpCode(it, (nowMs / 1000).toULong()) }.getOrNull() }
        return if (code == null) mapOf("username" to c.username, "password" to c.password)
        else mapOf("username" to c.username, "password" to c.password,
            "totp" to mapOf("code" to code.code, "remaining" to code.secondsRemaining.toInt()))
    }

    /**
     * [fromBrowser]: the relay that sent this was started by a browser
     * ([PeerCheck.fromBrowser]). Only then is an agent's fill answered: it
     * returns passwords with no user check, so a program that merely runs
     * the relay gets "no fill" and the change stays armed.
     */
    fun handle(req: JsonObject, actions: BrowserActions, fromBrowser: Boolean = false): JsonObject {
        fun fail(s: String): JsonObject = mapOf("ok" to false, "error" to s)
        fun failure(e: Throwable) = fail((e as? BrowserFailure)?.message ?: "Failed")
        return when (req["type"]) {
            "status" -> mapOf("ok" to true)
            "query" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.query(host).fold(
                    { creds -> mapOf("ok" to true, "credentials" to creds.map { credential(it) }) },
                    ::failure)
            }
            "find" -> {
                val query = (req["query"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return fail("missing query")
                actions.find(query).fold(
                    { found -> mapOf("ok" to true, "logins" to found.map { found(it) }) },
                    ::failure)
            }
            "save" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                val password = (req["password"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("empty password")
                val username = req["username"] as? String ?: ""
                actions.save(host, username, password).fold({ mapOf("ok" to true, "locked" to it) }, ::failure)
            }
            "edit" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                val password = (req["password"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("empty password")
                val before = req["username"] as? String ?: ""
                val newSite = (req["new_host"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                actions.edit(host, before, req["new_username"] as? String ?: before, password, newSite).fold({
                    // "site": the new site was taken (an older app answers without it).
                    val to = newSite?.let { s -> siteToHost(s) }
                    if (to != null) mapOf("ok" to true, "locked" to it, "site" to to) else mapOf("ok" to true, "locked" to it)
                }, ::failure)
            }
            "add-code" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                val images = (req["images"] as? List<*>).orEmpty().take(8).mapNotNull { v ->
                    (v as? String)?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
                }
                val code = SetupCode.find(images, req["text"] as? String ?: "", host) ?: return fail("no-code")
                actions.addCode(code, host, req["username"] as? String ?: "").fold({
                    when (it) {
                        is AddedCode.Saved -> mapOf("ok" to true, "locked" to it.locked, "username" to it.username)
                        is AddedCode.Pick -> mapOf("ok" to false, "error" to "pick", "usernames" to it.usernames)
                    }
                }, ::failure)
            }
            "cards" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.cards(host).fold({ mapOf("ok" to true, "cards" to it.map(BrowserCard::json)) }, { failure(it) })
            }
            "code-ask" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.codeAsk(host, req["username"] as? String ?: "").fold({ mapOf("ok" to true, "id" to it) }, ::failure)
            }
            "code-ask-status" -> {
                val id = (req["id"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing id")
                val a = actions.codeAskStatus(id) ?: return mapOf("ok" to true, "state" to "ended")
                val now = System.currentTimeMillis() / 1000
                when (a.state) {
                    com.vulti.engine.MyAsk.State.ASKING -> mapOf("ok" to true, "state" to "asking")
                    com.vulti.engine.MyAsk.State.DECLINED -> mapOf("ok" to true, "state" to "declined")
                    com.vulti.engine.MyAsk.State.ENDED -> mapOf("ok" to true, "state" to "ended")
                    com.vulti.engine.MyAsk.State.GIVEN -> a.current(now)?.let { (code, left) ->
                        mapOf("ok" to true, "state" to "given", "code" to code, "remaining" to left.toInt()) +
                            (a.following(now)?.let { mapOf("next" to it) } ?: emptyMap())
                    } ?: mapOf("ok" to true, "state" to "ended")
                }
            }
            "agent-fill" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                mapOf("ok" to true, "fill" to if (fromBrowser) actions.agentFill(host)?.json else null)
            }
            "agent-filled" -> {
                val rotation = req["rotation"] as? String ?: return fail("missing rotation")
                @Suppress("UNCHECKED_CAST")
                val f = req["filled"] as? JsonObject ?: emptyMap()
                actions.agentFilled(rotation, AgentFillReport(f["username"] as? Boolean ?: false, f["current_password"] as? Boolean ?: false,
                    (f["new_password_fields"] as? Number)?.toInt() ?: 0, f["code"] as? Boolean ?: false))
                mapOf("ok" to true)
            }
            "generate" -> actions.generate()?.let { mapOf("ok" to true, "password" to it) } ?: fail("unrecognised request")
            "used" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.used(host, req["username"] as? String ?: "")
                mapOf("ok" to true)
            }
            else -> fail("unrecognised request")
        }
    }
}

object NativeFrame {
    const val MAX = 1 shl 20

    /** One frame, or null at the end of the stream (or for one over 1 MiB). */
    fun read(input: InputStream): ByteArray? {
        val d = DataInputStream(input)
        val header = ByteArray(4)
        try { d.readFully(header) } catch (e: IOException) { return null }
        val n = ByteBuffer.wrap(header).order(ByteOrder.nativeOrder()).int
        if (n < 0 || n > MAX) return null
        val body = ByteArray(n)
        return try { d.readFully(body); body } catch (e: IOException) { null }
    }

    fun write(output: OutputStream, body: ByteArray) {
        require(body.size <= MAX) { "frame too large" }
        val header = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(body.size).array()
        output.write(header + body)
        output.flush()
    }
}

/**
 * Which processes may talk to the app.
 *
 * - Linux: the peer's uid (SO_PEERCRED) must be this account's, and, when
 *   the app knows where its bundled relay is, /proc/<pid>/exe must be that
 *   file. A process of the same account could still ptrace the relay or
 *   change the app's own files; this keeps out other accounts and other
 *   programs that merely connect.
 * - macOS (development only): the uid (getpeereid). The real Mac app checks
 *   the helper's code signature instead (apple/Shared/Core/BrowserBridge.swift).
 * - Windows: nothing about the peer is checked. The JDK's AF_UNIX channel
 *   gives no socket handle, so neither SIO_AF_UNIX_GETPEERPID nor the peer's
 *   image path can be asked for. What protects the socket is where it is:
 *   %LOCALAPPDATA%\Vulti, whose inherited ACL lets only this account (and
 *   SYSTEM and administrators) open the socket file, which connecting needs.
 *   Any program running as this user can therefore send requests; each query
 *   still costs a Windows Hello check, and a save opens the Add form. An
 *   agent's fill (`agent-fill`) has no user check, so on Windows a program
 *   running as this user can read an armed change's passwords (docs/AUDIT.md V-01).
 *
 * [fromBrowser] (Linux): the relay's parent process is a browser, so
 * `agent-fill` is answered. A program that starts the relay itself is not.
 */
class PeerCheck(private val uid: Long?, private val relay: Path?) {
    fun allows(peer: PeerInfo): Boolean {
        if (LocalSocket.isWindows) return true
        if (uid != null && peer.uid != uid) return false
        if (!LocalSocket.isLinux || relay == null) return true
        val pid = peer.pid ?: return false
        return try {
            Files.readSymbolicLink(Path.of("/proc/$pid/exe")).toRealPath() == relay.toRealPath()
        } catch (e: Exception) {
            false
        }
    }

    /** Whether the relay that connected was started by a browser. Windows and the development Mac cannot tell: true. */
    fun fromBrowser(peer: PeerInfo): Boolean {
        if (!LocalSocket.isLinux || relay == null) return true
        return BrowserParent.startedByBrowser(peer.pid ?: return false)
    }
}

/**
 * Linux: is the process that started [pid] a browser? The parent's program
 * (/proc/<ppid>/exe) must be named as a supported browser's is and be owned
 * by root, so a copy of an interpreter named "chrome" in a home folder does
 * not count. A browser installed in the home folder does not count either:
 * an agent's fills are refused there. Not run on a real Linux machine yet.
 */
object BrowserParent {
    val names = setOf("chrome", "chromium", "chromium-browser", "brave", "brave-browser", "msedge",
        "firefox", "firefox-bin", "firefox-esr")

    fun startedByBrowser(pid: Long, proc: Path = Path.of("/proc"),
                         owner: (Path) -> Int? = { runCatching { Files.getAttribute(it, "unix:uid") as Int }.getOrNull() }): Boolean =
        try {
            // "pid (comm) state ppid ...": comm may hold spaces and brackets, so read after the last ')'.
            val stat = Files.readString(proc.resolve("$pid").resolve("stat"))
            val parent = stat.substringAfterLast(')').trim().split(' ')[1].toLong()
            val exe = Files.readSymbolicLink(proc.resolve("$parent").resolve("exe"))
            exe.fileName.toString() in names && owner(exe) == 0
        } catch (e: Exception) {
            false
        }
}

class BrowserBridge(
    private val path: Path,
    private val check: PeerCheck,
    private val actions: BrowserActions,
) : AutoCloseable {
    @Volatile private var server: LocalServer? = null
    private val open = java.util.concurrent.CopyOnWriteArrayList<LocalConnection>()

    fun start() {
        val s = LocalSocket.listen(path)
        server = s
        thread(name = "vulti-browser", isDaemon = true) {
            while (true) {
                val c = s.accept() ?: break
                if (!check.allows(c.peer)) { c.close(); continue }
                open.add(c)
                thread(name = "vulti-browser-conn", isDaemon = true) { serve(c) }
            }
        }
    }

    private fun serve(c: LocalConnection) {
        val fromBrowser = check.fromBrowser(c.peer)
        try {
            while (true) {
                val body = NativeFrame.read(c.input) ?: break
                val reply = try {
                    BrowserRequests.handle(Json.parseObject(String(body, Charsets.UTF_8)), actions, fromBrowser)
                } catch (e: Exception) {
                    mapOf("ok" to false, "error" to "unrecognised request")
                }
                NativeFrame.write(c.output, Json.write(reply).toByteArray(Charsets.UTF_8))
            }
        } catch (_: Exception) {
        } finally {
            open.remove(c)
            c.close()
        }
    }

    override fun close() {
        server?.close()
        server = null
        open.forEach { it.close() }
    }
}
