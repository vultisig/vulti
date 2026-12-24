// Windows: who is calling the browser bridge (PeerCheck, docs/SPEC.md 6.22,
// docs/AUDIT.md V-01), and the listening socket that can say so.
//
// The bridge learns the caller's process id from the connection
// (SIO_AF_UNIX_GETPEERPID) and asks two things of that process:
// - its program, which must be the bundled vulti-relay;
// - who created the pipe it reads as stdin. A browser makes that pipe itself
//   when it starts a native host, directly or through cmd.exe, so a relay a
//   browser started reads from a browser's pipe. The parent process is not
//   used: on Windows any program can start a child under a parent it chooses
//   (PROC_THREAD_ATTRIBUTE_PARENT_PROCESS). Windows names the pipe's maker by
//   process id only, and gives a dead process's id to a new one, so the maker
//   must also still hold the pipe, as a browser does while its host runs.
//   Start times would not settle it: the relay can be started after the
//   browser that took over the id.
//
// Every step that fails means "not known", which PeerCheck refuses.
package com.vulti.desktop.core

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

/** What Windows says about a process; null where it does not say. */
interface WindowsProcesses {
    /** The program [pid] runs, as a full path. */
    fun image(pid: Long): Path?
    /**
     * The process that created the pipe [pid] has as its stdin, if it still has that pipe open:
     * otherwise its id may be another process's by now. Null too when stdin is no pipe.
     * Waits while [pid] is itself waiting to read that pipe. The relay is not when it connects:
     * it has read a frame and waits for the app's reply. Ask before replying.
     */
    fun stdinCreator(pid: Long): Long?
    /** Folders only an administrator can write to, where a browser's program must be: Program Files. */
    fun programFolders(): List<Path>
}

/**
 * Whether a relay was started by a browser. The browser's program must be
 * named as one and be under Program Files, which only an administrator can
 * write to: the counterpart of "owned by root" on Linux ([BrowserParent]). A
 * browser installed for one user (%LOCALAPPDATA%) is refused: any program of
 * that user could put its own code there under a browser's name.
 */
object WindowsBrowser {
    val names = setOf("chrome.exe", "chromium.exe", "msedge.exe", "brave.exe", "firefox.exe")

    fun startedRelay(relay: Long, processes: WindowsProcesses): Boolean {
        val creator = processes.stdinCreator(relay) ?: return false
        return isBrowser(processes.image(creator) ?: return false, processes.programFolders())
    }

    fun isBrowser(program: Path, folders: List<Path>): Boolean = try {
        // Real paths: a link or a short (8.3) name does not pass for the folder it is not in.
        val real = program.toRealPath()
        real.fileName.toString().lowercase() in names && folders.any { real.startsWith(it.toRealPath()) }
    } catch (e: Exception) {
        false
    }
}

@Suppress("FunctionName")
private interface ProcessApi : Library {
    fun OpenProcess(access: Int, inherit: Boolean, pid: Int): Pointer?
    fun GetCurrentProcess(): Pointer
    fun CloseHandle(h: Pointer): Boolean
    fun QueryFullProcessImageNameW(process: Pointer, flags: Int, name: CharArray, size: IntByReference): Boolean
    fun ReadProcessMemory(process: Pointer, address: Pointer, buffer: Pointer, size: Long, read: Pointer?): Boolean
    fun DuplicateHandle(from: Pointer, handle: Pointer, to: Pointer, out: PointerByReference, access: Int, inherit: Boolean, options: Int): Boolean
    fun GetNamedPipeServerProcessId(pipe: Pointer, pid: IntByReference): Boolean
    fun SetHandleInformation(h: Pointer, mask: Int, flags: Int): Boolean
}

@Suppress("FunctionName")
private interface NtApi : Library {
    fun NtQueryInformationProcess(process: Pointer, kind: Int, out: Pointer, size: Int, written: IntByReference?): Int
    fun NtQueryInformationFile(file: Pointer, status: Pointer, out: Pointer, size: Int, kind: Int): Int
}

@Suppress("FunctionName")
private interface ShellApi : Library {
    fun SHGetKnownFolderPath(id: Pointer, flags: Int, token: Pointer?, path: PointerByReference): Int
}

@Suppress("FunctionName")
private interface OleApi : Library {
    fun CoTaskMemFree(p: Pointer?)
}

/** The real [WindowsProcesses], for x64 (the only Windows build). */
object WinProcesses : WindowsProcesses {
    private val k by lazy { Native.load("kernel32", ProcessApi::class.java) }
    private val nt by lazy { Native.load("ntdll", NtApi::class.java) }

    private const val PROCESS_VM_READ = 0x0010
    private const val PROCESS_DUP_HANDLE = 0x0040
    private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
    private const val DUPLICATE_SAME_ACCESS = 2
    // PROCESS_BASIC_INFORMATION.PebBaseAddress, PEB.ProcessParameters, RTL_USER_PROCESS_PARAMETERS.StandardInput on x64.
    private const val PBI_SIZE = 48
    private const val PBI_PEB = 8L
    private const val PEB_PARAMETERS = 0x20L
    private const val PARAMETERS_STDIN = 0x20L
    /** FILE_INFORMATION_CLASS FileProcessIdsUsingFileInformation: a ULONG count, then ULONG_PTR ids. */
    private const val FILE_PROCESS_IDS = 47
    private const val MAX_HOLDERS = 1024

    private fun <T> process(pid: Long, access: Int, use: (Pointer) -> T?): T? {
        val h = k.OpenProcess(access, false, pid.toInt()) ?: return null
        return try { use(h) } finally { k.CloseHandle(h) }
    }

    override fun image(pid: Long): Path? = process(pid, PROCESS_QUERY_LIMITED_INFORMATION) { h ->
        val name = CharArray(32768)
        val size = IntByReference(name.size)
        if (k.QueryFullProcessImageNameW(h, 0, name, size)) Path.of(String(name, 0, size.value)) else null
    }

    override fun stdinCreator(pid: Long): Long? =
        process(pid, PROCESS_QUERY_LIMITED_INFORMATION or PROCESS_VM_READ or PROCESS_DUP_HANDLE) { h ->
            val info = Memory(PBI_SIZE.toLong())
            if (nt.NtQueryInformationProcess(h, 0, info, PBI_SIZE, null) != 0) return@process null
            val parameters = pointerAt(h, info.getPointer(PBI_PEB)?.share(PEB_PARAMETERS)) ?: return@process null
            val stdin = pointerAt(h, parameters.share(PARAMETERS_STDIN)) ?: return@process null
            val mine = PointerByReference()
            if (!k.DuplicateHandle(h, stdin, k.GetCurrentProcess(), mine, 0, false, DUPLICATE_SAME_ACCESS)) return@process null
            try {
                val creator = IntByReference()
                if (!k.GetNamedPipeServerProcessId(mine.value, creator)) return@process null
                (creator.value.toLong() and 0xffffffffL).takeIf { it in holders(mine.value) }
            } finally {
                k.CloseHandle(mine.value)
            }
        }

    /** The processes that have [file] (either end of a pipe) open now; none when Windows does not say. */
    private fun holders(file: Pointer): List<Long> {
        val out = Memory(8L + 8L * MAX_HOLDERS)
        if (nt.NtQueryInformationFile(file, Memory(16), out, out.size().toInt(), FILE_PROCESS_IDS) != 0) return emptyList()
        return List(out.getInt(0).coerceIn(0, MAX_HOLDERS)) { out.getLong(8L + 8L * it) }
    }

    private fun pointerAt(process: Pointer, address: Pointer?): Pointer? {
        if (address == null) return null
        val out = Memory(8)
        return if (k.ReadProcessMemory(process, address, out, 8, null)) out.getPointer(0) else null
    }

    // Asked of Windows, not read from the environment, which whoever started the app could have set.
    override fun programFolders(): List<Path> = folders

    private val folders: List<Path> by lazy {
        listOf("905e63b6-c1bf-494e-b29c-65b732d3d21a", // FOLDERID_ProgramFiles
            "7C5A40EF-A0FB-4BFC-874A-C0F2E0B9FA8E", // FOLDERID_ProgramFilesX86
        ).mapNotNull(::knownFolder)
    }

    private fun knownFolder(id: String): Path? {
        val shell = Native.load("shell32", ShellApi::class.java)
        val ole = Native.load("ole32", OleApi::class.java)
        val u = java.util.UUID.fromString(id)
        val guid = Memory(16)
        val b = java.nio.ByteBuffer.allocate(16)
        b.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt((u.mostSignificantBits ushr 32).toInt())
            .putShort((u.mostSignificantBits ushr 16).toShort())
            .putShort(u.mostSignificantBits.toShort())
        b.order(java.nio.ByteOrder.BIG_ENDIAN).putLong(u.leastSignificantBits)
        guid.write(0, b.array(), 0, 16)
        val out = PointerByReference()
        val hr = shell.SHGetKnownFolderPath(guid, 0, null, out)
        return try { if (hr == 0) Path.of(out.value.getWideString(0)) else null } finally { ole.CoTaskMemFree(out.value) }
    }

    /** Keeps a socket out of the programs this app starts. */
    internal fun noInherit(handle: Long) { k.SetHandleInformation(Pointer(handle), 1, 0) }
}

// ------------------------------------------------------------------- Winsock

/** SOCKET is a UINT_PTR: a Long on x64. */
@Suppress("FunctionName")
private interface Winsock : Library {
    fun WSAStartup(version: Short, data: Pointer): Int
    fun socket(domain: Int, type: Int, protocol: Int): Long
    fun bind(s: Long, addr: ByteArray, len: Int): Int
    fun listen(s: Long, backlog: Int): Int
    fun accept(s: Long, addr: Pointer?, len: Pointer?): Long
    fun recv(s: Long, buf: ByteArray, len: Int, flags: Int): Int
    fun send(s: Long, buf: ByteArray, len: Int, flags: Int): Int
    fun shutdown(s: Long, how: Int): Int
    fun closesocket(s: Long): Int
    fun WSAIoctl(s: Long, code: Int, input: Pointer?, inputLen: Int, out: IntByReference, outLen: Int, written: IntByReference, overlapped: Pointer?, done: Pointer?): Int

    companion object {
        const val AF_UNIX = 1
        const val SOCK_STREAM = 1
        const val INVALID = -1L
        /** From accept: that caller left before it was answered; the socket still listens. */
        const val WSAECONNRESET = 10054
        /** afunix.h: _WSAIOR(IOC_VENDOR, 256). */
        const val SIO_AF_UNIX_GETPEERPID = 0x58000100

        val api: Winsock by lazy {
            Native.load("ws2_32", Winsock::class.java).also {
                val r = it.WSAStartup(0x0202, Memory(512)) // WSADATA is 408 bytes on x64
                if (r != 0) throw IOException("WSAStartup: $r")
            }
        }
    }
}

/** AF_UNIX through Winsock, not java.nio: the JDK hands out no socket handle to ask the peer's process id of. */
internal class WinsockServer(private val path: Path) : LocalServer {
    private val c = Winsock.api
    private val s: Long
    @Volatile private var closed = false

    init {
        val p = path.toString().toByteArray(Charsets.UTF_8)
        if (p.size >= 108) throw IOException("socket path too long")
        s = c.socket(Winsock.AF_UNIX, Winsock.SOCK_STREAM, 0)
        if (s == Winsock.INVALID) throw IOException("socket: ${Native.getLastError()}")
        WinProcesses.noInherit(s)
        try {
            // struct sockaddr_un: u16 family, 108 bytes of path.
            val addr = ByteArray(110).also { it[0] = Winsock.AF_UNIX.toByte(); p.copyInto(it, 2) }
            if (c.bind(s, addr, addr.size) != 0) throw IOException("bind: ${Native.getLastError()}")
            if (c.listen(s, 8) != 0) throw IOException("listen: ${Native.getLastError()}")
        } catch (e: Exception) {
            c.closesocket(s)
            throw e
        }
    }

    override fun accept(): LocalConnection? {
        // close() closes the socket, which ends the wait with an error.
        var a: Long
        do { a = c.accept(s, null, null) } while (a == Winsock.INVALID && !closed && Native.getLastError() == Winsock.WSAECONNRESET)
        if (a == Winsock.INVALID) return null
        WinProcesses.noInherit(a)
        val pid = IntByReference()
        val known = c.WSAIoctl(a, Winsock.SIO_AF_UNIX_GETPEERPID, null, 0, pid, 4, IntByReference(), null, null) == 0
        return WinsockConnection(a, PeerInfo(if (known) pid.value.toLong() and 0xffffffffL else null, null))
    }

    override fun close() {
        if (closed) return
        closed = true
        c.closesocket(s)
        try { Files.deleteIfExists(path) } catch (_: IOException) {}
    }
}

private class WinsockConnection(private val s: Long, override val peer: PeerInfo) : LocalConnection {
    private val c = Winsock.api
    private val closed = java.util.concurrent.atomic.AtomicBoolean()

    override val input = object : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val buf = ByteArray(len)
            val n = c.recv(s, buf, len, 0)
            if (n <= 0) return -1
            buf.copyInto(b, off, 0, n)
            return n
        }
    }

    override val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var sent = 0
            while (sent < len) {
                val chunk = b.copyOfRange(off + sent, off + len)
                val n = c.send(s, chunk, chunk.size, 0)
                if (n <= 0) throw IOException("closed")
                sent += n
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        c.shutdown(s, 2)
        c.closesocket(s)
    }
}
