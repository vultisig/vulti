// A Unix domain socket server for the browser relay (Platform.browserSocket),
// with what each system can say about the process on the other end.
//
// - Linux and macOS: libc through JNA, so the app has the connection's file
//   descriptor and can ask the kernel who connected (Linux SO_PEERCRED: pid,
//   uid; macOS getpeereid and LOCAL_PEERPID).
// - Windows (10 1803+): AF_UNIX through java.nio. The JDK gives no handle, so
//   nothing about the peer is known here (see PeerCheck).
package com.vulti.desktop.core

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

/** Who connected, as far as the system says: null where it does not. */
data class PeerInfo(val pid: Long?, val uid: Long?)

/** One accepted connection. */
interface LocalConnection : AutoCloseable {
    val peer: PeerInfo
    val input: InputStream
    val output: OutputStream
}

/** A listening socket. [accept] blocks until a connection comes, or returns null once closed. */
interface LocalServer : AutoCloseable {
    fun accept(): LocalConnection?
}

object LocalSocket {
    private val os = System.getProperty("os.name").orEmpty().lowercase()
    val isLinux = os.startsWith("linux")
    val isMac = os.startsWith("mac") || os.startsWith("darwin")
    val isWindows = os.startsWith("windows")

    /**
     * Listens at [path]: its folder is made owner-only, a stale socket file is
     * removed, and the socket file is 0600 where the system has modes.
     */
    fun listen(path: Path): LocalServer {
        path.parent?.let { Fs.ensureDir(it) }
        Files.deleteIfExists(path)
        return if (isLinux || isMac) PosixServer(path) else NioServer(path)
    }

    /** A client connection (tests, and a second launch of the app). */
    fun connect(path: Path): SocketChannel = SocketChannel.open(StandardProtocolFamily.UNIX).apply {
        connect(UnixDomainSocketAddress.of(path))
    }
}

// ------------------------------------------------------------------ java.nio

private class NioServer(private val path: Path) : LocalServer {
    private val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(path)) }

    override fun accept(): LocalConnection? {
        val c = try { channel.accept() } catch (e: IOException) { return null }
        return object : LocalConnection {
            override val peer = PeerInfo(null, null)
            override val input: InputStream = Channels.newInputStream(c)
            override val output: OutputStream = Channels.newOutputStream(c)
            override fun close() { try { c.close() } catch (_: IOException) {} }
        }
    }

    override fun close() {
        try { channel.close() } catch (_: IOException) {}
        try { Files.deleteIfExists(path) } catch (_: IOException) {}
    }
}

// --------------------------------------------------------------------- POSIX

@Suppress("FunctionName")
private interface LibC : Library {
    fun socket(domain: Int, type: Int, protocol: Int): Int
    fun bind(fd: Int, addr: ByteArray, len: Int): Int
    fun listen(fd: Int, backlog: Int): Int
    fun accept(fd: Int, addr: Pointer?, len: Pointer?): Int
    fun read(fd: Int, buf: ByteArray, count: NativeLong): NativeLong
    fun send(fd: Int, buf: ByteArray, count: NativeLong, flags: Int): NativeLong
    fun close(fd: Int): Int
    fun shutdown(fd: Int, how: Int): Int
    fun poll(fds: ByteArray, nfds: NativeLong, timeout: Int): Int
    fun getsockopt(fd: Int, level: Int, name: Int, value: ByteArray, len: IntArray): Int
    fun setsockopt(fd: Int, level: Int, name: Int, value: IntArray, len: Int): Int
    fun chmod(path: String, mode: Int): Int
    fun getuid(): Int
    fun getpeereid(fd: Int, uid: IntArray, gid: IntArray): Int
}

private object Posix {
    val c: LibC by lazy { Native.load("c", LibC::class.java) }
    const val AF_UNIX = 1
    const val SOCK_STREAM = 1
    const val EINTR = 4
    const val POLLIN: Short = 1
    // Linux
    const val SOL_SOCKET_LINUX = 1
    const val SO_PEERCRED = 17
    const val MSG_NOSIGNAL = 0x4000
    // macOS
    const val SOL_SOCKET_MAC = 0xffff
    const val SO_NOSIGPIPE = 0x1022
    const val SOL_LOCAL = 0
    const val LOCAL_PEERPID = 2

    fun check(r: Int, what: String): Int {
        if (r < 0) throw IOException("$what: errno ${Native.getLastError()}")
        return r
    }

    /** struct sockaddr_un for [path]: Linux u16 family + 108 bytes; macOS u8 length, u8 family + 104 bytes. */
    fun address(path: Path): ByteArray {
        val p = path.toString().toByteArray()
        val max = if (LocalSocket.isMac) 104 else 108
        if (p.size >= max) throw IOException("socket path too long")
        return if (LocalSocket.isMac) {
            ByteArray(2 + max).also { a -> a[0] = (2 + p.size + 1).toByte(); a[1] = AF_UNIX.toByte(); p.copyInto(a, 2) }
        } else {
            // sa_family_t is a native-endian u16; every Linux target here is little-endian.
            ByteArray(2 + max).also { a -> a[0] = AF_UNIX.toByte(); a[1] = 0; p.copyInto(a, 2) }
        }
    }

    /** Who is on the other end of [fd]. */
    fun peer(fd: Int): PeerInfo {
        if (LocalSocket.isLinux) {
            val cred = ByteArray(12) // struct ucred { pid_t pid; uid_t uid; gid_t gid; }
            val len = intArrayOf(12)
            if (c.getsockopt(fd, SOL_SOCKET_LINUX, SO_PEERCRED, cred, len) != 0) return PeerInfo(null, null)
            val b = java.nio.ByteBuffer.wrap(cred).order(java.nio.ByteOrder.nativeOrder())
            return PeerInfo(b.getInt(0).toLong(), b.getInt(4).toLong() and 0xffffffffL)
        }
        val uid = IntArray(1)
        val gid = IntArray(1)
        val u = if (c.getpeereid(fd, uid, gid) == 0) uid[0].toLong() and 0xffffffffL else null
        val pidBuf = ByteArray(4)
        val len = intArrayOf(4)
        val pid = if (c.getsockopt(fd, SOL_LOCAL, LOCAL_PEERPID, pidBuf, len) == 0) {
            java.nio.ByteBuffer.wrap(pidBuf).order(java.nio.ByteOrder.nativeOrder()).getInt(0).toLong()
        } else null
        return PeerInfo(pid, u)
    }
}

private class PosixServer(private val path: Path) : LocalServer {
    private val c = Posix.c
    private val fd: Int
    @Volatile private var closed = false

    init {
        fd = Posix.check(c.socket(Posix.AF_UNIX, Posix.SOCK_STREAM, 0), "socket")
        try {
            val addr = Posix.address(path)
            Posix.check(c.bind(fd, addr, addr.size), "bind")
            // The folder is owner-only already; the socket file too, so no other account can connect.
            c.chmod(path.toString(), "600".toInt(8))
            Posix.check(c.listen(fd, 8), "listen")
        } catch (e: Exception) {
            c.close(fd)
            throw e
        }
    }

    override fun accept(): LocalConnection? {
        val pfd = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder())
        while (!closed) {
            // Polled with a timeout, so close() ends the wait on every system.
            pfd.clear(); pfd.putInt(0, fd); pfd.putShort(4, Posix.POLLIN); pfd.putShort(6, 0)
            val r = c.poll(pfd.array(), NativeLong(1), 250)
            if (closed) return null
            if (r < 0 && Native.getLastError() != Posix.EINTR) return null
            if (r <= 0) continue
            val cfd = c.accept(fd, null, null)
            if (cfd < 0) { if (Native.getLastError() == Posix.EINTR) continue else return null }
            if (LocalSocket.isMac) c.setsockopt(cfd, Posix.SOL_SOCKET_MAC, Posix.SO_NOSIGPIPE, intArrayOf(1), 4)
            return PosixConnection(cfd, Posix.peer(cfd))
        }
        return null
    }

    override fun close() {
        if (closed) return
        closed = true
        c.close(fd)
        try { Files.deleteIfExists(path) } catch (_: IOException) {}
    }
}

private class PosixConnection(private val fd: Int, override val peer: PeerInfo) : LocalConnection {
    private val c = Posix.c
    @Volatile private var closed = false

    override val input = object : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val buf = if (off == 0 && len == b.size) b else ByteArray(len)
            while (true) {
                val n = c.read(fd, buf, NativeLong(len.toLong())).toInt()
                if (n < 0 && Native.getLastError() == Posix.EINTR) continue
                if (n <= 0) return -1
                if (buf !== b) buf.copyInto(b, off, 0, n)
                return n
            }
        }
    }

    override val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var sent = 0
            val flags = if (LocalSocket.isLinux) Posix.MSG_NOSIGNAL else 0
            while (sent < len) {
                val chunk = b.copyOfRange(off + sent, off + len)
                val n = c.send(fd, chunk, NativeLong(chunk.size.toLong()), flags).toInt()
                if (n < 0 && Native.getLastError() == Posix.EINTR) continue
                if (n <= 0) throw IOException("closed")
                sent += n
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        c.shutdown(fd, 2)
        c.close(fd)
    }
}
