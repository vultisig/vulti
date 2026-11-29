// One app per account. The first launch holds a lock on <dataDir>/app.lock
// and listens on 127.0.0.1; a later launch (a second click, the browser
// relay starting the app, an otpauth:// link) finds it there, hands over its
// arguments and exits, and the first brings its window forward. The port and
// a random token are in <dataDir>/app.port, owner-only, so only this account
// can ask: a connection without the token is closed unanswered.
package com.vulti.desktop.core

import com.vulti.engine.Json
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlin.concurrent.thread

class SingleInstance(private val dataDir: Path) : AutoCloseable {
    private var channel: FileChannel? = null
    private var lock: FileLock? = null
    private var server: ServerSocket? = null
    private val token = Fs.randomName()

    /** Called on a listener thread with a later launch's arguments. */
    @Volatile var onRaise: (List<String>) -> Unit = {}

    /**
     * True: this is the first launch, which now listens for later ones.
     * False: another is running and has been given [args] (or could not be
     * reached; it is starting up or stuck), so this one should exit.
     */
    fun acquire(args: List<String>): Boolean {
        Fs.ensureDir(dataDir)
        val ch = FileChannel.open(dataDir.resolve("app.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        // Held by another process: null. Held in this JVM (tests): OverlappingFileLockException.
        val l = try { ch.tryLock() } catch (e: IOException) { null } catch (e: java.nio.channels.OverlappingFileLockException) { null }
        if (l == null) {
            ch.close()
            forward(args)
            return false
        }
        channel = ch
        lock = l
        val s = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = s
        Fs.writeAtomic(dataDir.resolve("app.port"), "${s.localPort} $token".toByteArray())
        thread(name = "vulti-single", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                thread(name = "vulti-single-conn", isDaemon = true) { serve(c) }
            }
        }
        return true
    }

    private fun serve(c: Socket) {
        c.use { answer(it) }
    }

    private fun answer(c: Socket) {
        try {
            c.soTimeout = 5_000
            val line = c.getInputStream().bufferedReader().readLine() ?: return
            if (line.length > 64 * 1024) return
            val m = Json.parseObject(line)
            val sent = (m["token"] as? String)?.toByteArray() ?: return
            if (!MessageDigest.isEqual(sent, token.toByteArray())) return
            val args = (m["args"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
            onRaise(args)
            c.getOutputStream().apply { write("ok\n".toByteArray()); flush() }
        } catch (_: Exception) {
        }
    }

    /** Gives [args] to the running app without taking its place (`Vulti --remind`). False: none is running, or it could not be reached. */
    fun tell(args: List<String>): Boolean = forward(args)

    /** Gives [args] to the running app. False when it could not be reached. */
    private fun forward(args: List<String>): Boolean = try {
        val (port, tok) = Files.readString(dataDir.resolve("app.port")).trim().split(' ').let { it[0].toInt() to it[1] }
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2_000)
            s.soTimeout = 5_000
            s.getOutputStream().apply { write((Json.write(mapOf("token" to tok, "args" to args)) + "\n").toByteArray()); flush() }
            s.getInputStream().bufferedReader().readLine() == "ok"
        }
    } catch (e: Exception) {
        false
    }

    override fun close() {
        try { server?.close() } catch (_: IOException) {}
        try { lock?.release() } catch (_: IOException) {}
        try { channel?.close() } catch (_: IOException) {}
    }
}
