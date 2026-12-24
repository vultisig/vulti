// The browser extension's requests (docs/SPEC.md 8.4), relayed by the bundled
// vulti-relay over the Unix domain socket Platform.browserSocket. Frames are
// the browser's: a 4-byte length in native byte order, then UTF-8 JSON, at
// most 1 MiB. Like apple/Shared/Core/BrowserBridge.swift:
//   {"type":"status"}                                  -> {"ok":true,"locked":B}
//   {"type":"query","host":H}                          -> {"ok":true,"credentials":[{username,password,totp?}]}
//     totp: {"code","remaining","next"?,"period"?}, the current one-time code and its seconds,
//     and the code after it with how long each lasts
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
//   {"type":"agent-filled","rotation":R,"filled":{username,current_password,new_password_fields,code,reason?,after_submit?:{left_form,error_shown,asks_code}}} -> {"ok":true}
//   {"type":"code-ask","host":H,"username":U}         -> {"ok":true,"id":I}  (a member's shared login whose code the owner keeps, SPEC.md 6.30)
//   {"type":"code-ask-status","id":I}                  -> {"ok":true,"state":"asking"|"given"|"declined"|"ended","code"?,"remaining"?}
//     Save 2FA code: the first QR (or `text`) holding a setup code goes on
//     H's login (U, or the only one) after one user check, like an edit;
//     {"ok":false,"error":"no-code"} when none reads,
//     {"ok":false,"error":"pick","usernames":[...]} when H has several and U is empty
//   Two vaults on this computer (docs/APP-PROTOCOL.md "Homes"): only the one in front answers. `status` adds
//     "homes":[{"home":N,"colour":"<name>","mark":M,"active":true|false},...] (the one in front first); each of
//     `credentials`, `logins` and `cards` carries "mark":M, and `used`, `code-ask`, `edit` and `add-code` echo it:
//     {"ok":false,"error":"gone"} when that is no longer the vault in front (`save` carries none: it goes to
//     the one in front when it arrives). `code-ask-status` for an ask made of another vault: "gone" too.
//   {"type":"front","mark":M}                          -> a fresh `status`: that vault is in front now.
//     Checked in this order: "gone" for a mark no vault here has; the vault already in front: done (also
//     with it open, or something in progress); {"ok":false,"error":"open"} while a vault is open; "busy" while
//     anything of the vault in front is still in progress in the app (a flow, a user check, a setup, the
//     colour picker): nothing changed. With one vault none of these is sent.
//   errors                                             -> {"ok":false,"error":"..."}
// One thread per connection; each request is answered before the next is read.
package com.vulti.desktop.core

import com.vulti.engine.tr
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

/**
 * The popup's Generate options (APP-UI.md): words, Numbers and Special
 * character are the forms' kept options, changed for them too; [max] is the
 * longest the site allows, for that one password. Null: the kept one.
 */
data class BrowserGenStyle(val words: Int? = null, val digits: Boolean? = null, val special: Boolean? = null, val max: Int? = null)

/** A generated password and the options it was made with. */
data class BrowserGenerated(val password: String, val words: Int, val digits: Boolean, val special: Boolean)

/** What the app does for each request. Both block until there is an answer. */
interface BrowserActions {
    /** The Get flow for exactly [host]: one user check, one lookup, never a name lookup. Empty: none found. */
    fun query(host: String): Result<List<Credential>>
    /** The popup's search: the locked home's Get for [query], logins only, one user check. Empty: none found. */
    fun find(query: String): Result<List<FoundLogin>> = Result.failure(BrowserFailure("unrecognised request"))
    /** The Add form prefilled; the answer comes when the user saves or closes it. True: a locked save. */
    fun save(host: String, username: String, password: String): Result<Boolean>
    /** A login the extension got and filled: noted for Recent, as a Copy from a locked Get is. */
    /**
     * [on]: the page a login the search found was filled on, when it is saved for another site
     * ([host]): that page's site joins its alternate sites (SPEC.md 6.32). True when it was added or noted.
     */
    fun used(host: String, username: String, on: String? = null): Boolean = false
    /** A new password, as the forms' Generate makes it. Null: none. */
    fun generate(style: BrowserGenStyle? = null): BrowserGenerated? = null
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
    /** Whether the vault is locked on this computer, for `status`; null: not told. */
    fun locked(): Boolean? = null
    /** A member asks the owner's devices for this login's code (SPEC.md 6.30): the ask's id. */
    fun codeAsk(host: String, username: String): Result<String> = Result.failure(BrowserFailure("unrecognised request"))
    /** A member's ask and its answer now, or null. */
    fun codeAskStatus(id: String): com.vulti.engine.MyAsk? = null
    /** [id] is an ask of another vault than the one in front: `code-ask-status` answers "gone". */
    fun codeAskGone(id: String): Boolean = false
    /**
     * The extension filled [username] on [host]: if its code needs two devices, this computer's piece
     * goes to the vault's other devices with the ask to send the code back (SPEC.md 6.23). The id to
     * ask [codeAskStatus] with; null: nothing to wait for.
     */
    fun askHeldCode(host: String, username: String): String? = null
    /** A page on [host] has a password form: the agent's armed rotation for that site, once (SPEC.md 6.22). */
    fun agentFill(host: String): AgentFill? = null
    /** What the extension filled for an agent's rotation. */
    fun agentFilled(rotation: String, report: AgentFillReport) {}

    // Two vaults on this computer (docs/APP-PROTOCOL.md "Homes"): the extension is answered by the one in front only.

    /** Each vault here, the one in front first; null with one vault. */
    fun homes(): List<BrowserHome>? = null
    /** The mark of the vault these answers are of: every row carries it. Null: none to tell. */
    fun mark(): String? = null
    /**
     * These answers, fixed on the vault that is in front now: the whole request is answered by it, whatever
     * comes to the front meanwhile. Null: these answers are of one vault as they are.
     */
    fun fixed(): BrowserActions? = null
    /** `front`: the vault with [mark] comes to the front. Null: done (also when it is in front already); "gone": no vault here has that mark; "open" while a vault is open; "busy" while something is in progress. */
    fun front(mark: String): String? = "gone"
}

/** One vault on this computer, for `status`: its number, colour and mark, and whether it is the one in front. */
data class BrowserHome(val home: Int, val colour: String, val mark: String, val active: Boolean)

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

    /**
     * A code for the extension: {"code","remaining"}, and the code after it too
     * with how long each lasts (not a card's CVV): the popup shows it when this
     * one runs out, with no second check.
     */
    fun codeNow(totp: Totp, nowMs: Long): Map<String, Any?>? {
        val code = runCatching { totpCode(totp, (nowMs / 1000).toULong()) }.getOrNull() ?: return null
        val next = totp.takeIf { !it.fixed }
            ?.let { runCatching { totpCode(it, (nowMs / 1000).toULong() + code.secondsRemaining.toULong()) }.getOrNull() }
            ?.takeIf { it.code != code.code }
        return mapOf("code" to code.code, "remaining" to code.secondsRemaining.toInt()) +
            (if (next != null) mapOf("next" to next.code, "period" to totp.period.toInt()) else emptyMap())
    }

    fun credential(c: Credential, nowMs: Long = System.currentTimeMillis()): JsonObject =
        // Used lately on a device of the vault: the chooser lists it under Recent.
        login(c, nowMs).let { if (c.recent) it + ("recent" to true) else it }
            // The page's site is one of this login's alternate sites: the site it is saved for.
            .let { if (c.home.isNotEmpty()) it + ("site" to c.home) else it }

    private fun login(c: Credential, nowMs: Long): JsonObject {
        // Needs two devices (SPEC.md 6.23): the Get sent this piece on; the popup says the code is ready there.
        if ((c.totp?.piece?.toInt() ?: 0) != 0) return mapOf("username" to c.username, "password" to c.password, "codeElsewhere" to true)
        // A member's shared login: the owner keeps its code; the popup can ask for it (SPEC.md 6.30).
        if (c.totp?.let { it.secret.isEmpty() && it.piece.toInt() == 0 } == true)
            return mapOf("username" to c.username, "password" to c.password, "ownerCode" to true)
        val code = c.totp?.let { runCatching { totpCode(it, (nowMs / 1000).toULong()) }.getOrNull() }
        if (code == null) return mapOf("username" to c.username, "password" to c.password)
        return mapOf("username" to c.username, "password" to c.password, "totp" to codeNow(c.totp!!, nowMs)!!)
    }

    /**
     * [fromBrowser]: the relay that sent this was started by a browser
     * ([PeerCheck.fromBrowser]). Only then is an agent's fill answered: it
     * returns passwords with no user check, so a program that merely runs
     * the relay gets "no fill" and the change stays armed.
     */
    fun handle(req: JsonObject, front: BrowserActions, fromBrowser: Boolean = false): JsonObject {
        fun fail(s: String): JsonObject = mapOf("ok" to false, "error" to s)
        fun failure(e: Throwable) = fail((e as? BrowserFailure)?.message ?: tr("Failed"))
        fun status(a: BrowserActions): JsonObject =
            (a.locked()?.let { mapOf("ok" to true, "locked" to it) } ?: mapOf("ok" to true)) +
                (a.homes()?.let { hs -> mapOf("homes" to hs.map { h ->
                    mapOf("home" to h.home.toLong(), "colour" to h.colour, "mark" to h.mark, "active" to h.active) }) } ?: emptyMap())
        val type = req["type"] ?: req["t"]
        // `front`: the other vault here comes to the front, only while none is open. The answer is a fresh `status`.
        if (type == "front") {
            val to = (req["mark"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("gone")
            return front.front(to)?.let { fail(it) } ?: status(front)
        }
        // The vault in front when the request arrives answers all of it. A request about a row (`used`,
        // `code-ask`, `edit`, `add-code`) echoes its row's "mark": not that vault's, and nothing is done.
        val actions = front.fixed() ?: front
        // Every row says which vault served it, and nothing else about the vaults here.
        val mark = actions.mark()
        if (type == "used" || type == "code-ask" || type == "edit" || type == "add-code") {
            val echoed = req["mark"] as? String
            // (With one vault an older extension's request has no mark: it is that vault's.)
            if (if (echoed == null) actions.homes() != null else echoed != mark) return fail("gone")
        }
        fun JsonObject.marked(): JsonObject = if (mark == null) this else this + mapOf("mark" to mark)
        return when (type) {
            // "locked": the popup, open while the vault unlocks, sees it and carries on.
            // "homes": with two vaults, each one's number, colour and mark, the one in front ("active") first.
            "status" -> status(actions)
            "query" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.query(host).fold(
                    { creds -> mapOf("ok" to true, "credentials" to creds.map { credential(it).marked() }) },
                    ::failure)
            }
            "find" -> {
                val query = (req["query"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return fail("missing query")
                actions.find(query).fold(
                    { found -> mapOf("ok" to true, "logins" to found.map { found(it).marked() }) },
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
                        // Saved in the open vault: its code now, for the popup to show.
                        is AddedCode.Saved -> mapOf("ok" to true, "locked" to it.locked, "username" to it.username) +
                            (if (it.locked) emptyMap() else codeNow(code, System.currentTimeMillis())?.let { t -> mapOf("totp" to t) } ?: emptyMap())
                        is AddedCode.Pick -> mapOf("ok" to false, "error" to "pick", "usernames" to it.usernames)
                    }
                }, ::failure)
            }
            "cards" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.cards(host).fold({ mapOf("ok" to true, "cards" to it.map { c -> (c.json as JsonObject).marked() }) }, { failure(it) })
            }
            "code-ask" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                actions.codeAsk(host, req["username"] as? String ?: "").fold({ mapOf("ok" to true, "id" to it) }, ::failure)
            }
            "code-ask-status" -> {
                val id = (req["id"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing id")
                if (actions.codeAskGone(id)) return fail("gone")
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
                val after = (f["after_submit"] as? Map<*, *>)?.let {
                    AgentAfterSubmit(it["left_form"] as? Boolean ?: false, it["error_shown"] as? Boolean ?: false, it["asks_code"] as? Boolean ?: false)
                }
                actions.agentFilled(rotation, AgentFillReport(f["username"] as? Boolean ?: false, f["current_password"] as? Boolean ?: false,
                    (f["new_password_fields"] as? Number)?.toInt() ?: 0, f["code"] as? Boolean ?: false,
                    (f["reason"] as? String)?.takeIf { it in AgentFillReport.REASONS }, after))
                mapOf("ok" to true)
            }
            "generate" -> {
                val o = req["style"] as? Map<*, *>
                val style = o?.let { BrowserGenStyle((it["words"] as? Number)?.toInt(), it["digits"] as? Boolean, it["special"] as? Boolean, (it["max"] as? Number)?.toInt()) }
                actions.generate(style)?.let {
                    mapOf("ok" to true, "password" to it.password, "style" to mapOf("words" to it.words.toLong(), "digits" to it.digits, "special" to it.special))
                } ?: fail("unrecognised request")
            }
            "used" -> {
                val host = (req["host"] as? String)?.takeIf { it.isNotEmpty() } ?: return fail("missing host")
                val on = (req["on"] as? String)?.takeIf { it.isNotEmpty() }
                // "added": the page's site is now one of the login's alternate sites (at the next unlock, when locked).
                val username = req["username"] as? String ?: ""
                val added = actions.used(host, username, on)
                // "codeId": the login's code needs two devices and was asked of the vault's other
                // devices (Send code there); code-ask-status with it tells when the code comes.
                val codeId = actions.askHeldCode(host, username)
                mapOf("ok" to true) + (if (added) mapOf("added" to true) else emptyMap()) +
                    (if (codeId != null) mapOf("codeId" to codeId) else emptyMap())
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
 * - Windows: the peer's program must be the bundled relay's file
 *   (WindowsCaller.kt). The socket is in %LOCALAPPDATA%\Vulti, whose
 *   inherited ACL keeps other accounts out. As on Linux, a program of the
 *   same account could still tamper with the relay's process, the app or the
 *   browser; this keeps out programs that merely connect or start the relay.
 *
 * [fromBrowser]: a browser started the relay, so `agent-fill`, which has no
 * user check, is answered (docs/AUDIT.md V-01). A program that starts the
 * relay itself is not. Linux: the relay's parent process ([BrowserParent]);
 * Windows: who made the relay's stdin ([WindowsBrowser]).
 */
class PeerCheck(private val uid: Long?, private val relay: Path?,
                private val windows: WindowsProcesses? = if (LocalSocket.isWindows) WinProcesses else null) {
    fun allows(peer: PeerInfo): Boolean {
        if (windows != null) return relay == null || isRelay(peer) { windows.image(it) }
        if (uid != null && peer.uid != uid) return false
        if (!LocalSocket.isLinux || relay == null) return true
        return isRelay(peer) { Files.readSymbolicLink(Path.of("/proc/$it/exe")) }
    }

    private fun isRelay(peer: PeerInfo, image: (Long) -> Path?): Boolean = try {
        val program = peer.pid?.let(image)
        program != null && program.toRealPath() == relay!!.toRealPath()
    } catch (e: Exception) {
        false
    }

    /** Whether the relay that connected was started by a browser. The development Mac cannot tell: true. */
    fun fromBrowser(peer: PeerInfo): Boolean {
        if (windows != null) return try { WindowsBrowser.startedRelay(peer.pid ?: return false, windows) } catch (e: Exception) { false }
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
