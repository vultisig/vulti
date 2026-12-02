// The browser extension's requests (docs/SPEC.md 8.4), relayed by the bundled
// vulti-relay over the Unix domain socket Platform.browserSocket. Frames are
// the browser's: a 4-byte length in native byte order, then UTF-8 JSON, at
// most 1 MiB. Like apple/Shared/Core/BrowserBridge.swift:
//   {"type":"status"}                                  -> {"ok":true}
//   {"type":"query","host":H}                          -> {"ok":true,"credentials":[{username,password,totp?}]}
//     totp: {"code","remaining"}, the current one-time code and its seconds
//     left; the secret itself never leaves the app
//   {"type":"save","host":H,"username":U,"password":P} -> {"ok":true,"locked":Bool}
//   errors                                             -> {"ok":false,"error":"..."}
// One thread per connection; each request is answered before the next is read.
package com.vulti.desktop.core

import com.vulti.engine.Json
import com.vulti.engine.JsonObject
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.totpCode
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
    /** The Add form prefilled; the answer comes when the user saves or closes it. True: a locked save. */
    fun save(host: String, username: String, password: String): Result<Boolean>
    /** A login the extension got and filled: noted for Recent, as a Copy from a locked Get is. */
    fun used(host: String, username: String) {}
    /** A new password, as the forms' Generate makes it. Null: none. */
    fun generate(): String? = null
    /** The login on [host] named [before] gets [username] and [password], after one user check. True: a locked Edit. */
    fun edit(host: String, before: String, username: String, password: String): Result<Boolean> =
        Result.failure(BrowserFailure("unrecognised request"))
}

object BrowserRequests {
    /** One login for the extension: with its current one-time code, if it has one. */
    fun credential(c: Credential, nowMs: Long = System.currentTimeMillis()): JsonObject {
        // Needs two devices (SPEC.md 6.23): the Get sent this piece on; the popup says the code is ready there.
        if ((c.totp?.piece?.toInt() ?: 0) != 0) return mapOf("username" to c.username, "password" to c.password, "codeElsewhere" to true)
        val code = c.totp?.let { runCatching { totpCode(it, (nowMs / 1000).toULong()) }.getOrNull() }
        return if (code == null) mapOf("username" to c.username, "password" to c.password)
        else mapOf("username" to c.username, "password" to c.password,
            "totp" to mapOf("code" to code.code, "remaining" to code.secondsRemaining.toInt()))
    }

    fun handle(req: JsonObject, actions: BrowserActions): JsonObject {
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
                actions.edit(host, before, req["new_username"] as? String ?: before, password)
                    .fold({ mapOf("ok" to true, "locked" to it) }, ::failure)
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
 *   still costs a Windows Hello check, and a save opens the Add form.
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
        try {
            while (true) {
                val body = NativeFrame.read(c.input) ?: break
                val reply = try {
                    BrowserRequests.handle(Json.parseObject(String(body, Charsets.UTF_8)), actions)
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
