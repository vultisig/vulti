// The phone's and the watch's own Bluetooth link (docs/APP-PROTOCOL.md "A
// watch and its phone"): a socket between two devices the system has paired,
// with no Google Play services. In the phone app and the watch app. It
// carries sealed, pinned sessions, so it is trusted with nothing but delivery.
package com.vulti.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.vulti.engine.MessageLink
import com.vulti.engine.WatchLink
import java.io.DataInputStream
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread

/**
 * The watch listens while its app is in front; the phone connects while its
 * own is, and tries again until the watch answers. Each message is its length
 * (4 bytes, big-endian) and its bytes: the socket keeps their order.
 */
class BluetoothLink(context: Context, private val watch: Boolean, private val changed: () -> Unit) : MessageLink {
    private val app = context.applicationContext
    override val maxMessage = 60_000
    val link = WatchLink(this)

    private val lock = Object()
    private var on = false
    /** The run of [setOn] that counts: an older one's threads stop. */
    private var run = 0
    private var socket: BluetoothSocket? = null
    private var server: BluetoothServerSocket? = null
    /** Connecting: closed to end a `connect` that is waiting. */
    private var trying: BluetoothSocket? = null
    /** Every paired watch was tried since the link was turned on. */
    private var tried = false

    private val adapter get() = app.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }

    val enabled: Boolean get() = adapter != null

    /** Android has given the app "Nearby devices": without it no paired device can be seen. */
    val allowed: Boolean get() = app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** The other app is there and takes messages. */
    val reachable: Boolean get() = synchronized(lock) { socket != null }

    /** On, not connected, and not every watch tried yet: worth a short wait. */
    val connecting: Boolean get() = synchronized(lock) { on && socket == null && !tried }

    /** Phone: the paired watches, the one that answered last first. */
    @SuppressLint("MissingPermission")
    fun watches(): List<BluetoothDevice> {
        if (!allowed) return emptyList()
        val last = prefs.getString(LAST, null)
        return try {
            adapter?.bondedDevices.orEmpty().filter { it.address == last || isWatch(it) }.sortedByDescending { it.address == last }
        } catch (e: Exception) { emptyList() }
    }

    /** By its class; a debug build takes any paired device, for two emulators. */
    @SuppressLint("MissingPermission")
    private fun isWatch(d: BluetoothDevice): Boolean = debuggable ||
        d.bluetoothClass?.majorDeviceClass.let { it == BluetoothClass.Device.Major.WEARABLE || it == BluetoothClass.Device.Major.UNCATEGORIZED }

    private val debuggable get() = app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val prefs get() = app.getSharedPreferences("watch-link", Context.MODE_PRIVATE)

    /** On while this app is in front (and, on the phone, has a watch to reach). Off ends the connection. */
    fun setOn(want: Boolean) {
        val mine = synchronized(lock) {
            if (on == want) return
            on = want
            run++
            tried = false
            run
        }
        if (!want) { drop(); return }
        thread(name = "vulti-bluetooth", isDaemon = true) { if (watch) listen(mine) else seek(mine) }
    }

    private fun going(mine: Int) = synchronized(lock) { on && run == mine }

    private fun drop() {
        val open = synchronized(lock) {
            listOfNotNull<java.io.Closeable>(socket, server, trying).also { socket = null; server = null; trying = null; lock.notifyAll() }
        }
        open.forEach { try { it.close() } catch (e: Exception) {} }
        link.closeAll()
        changed()
    }

    private fun pause(mine: Int, ms: Long) = synchronized(lock) { if (on && run == mine) lock.wait(ms) }

    // ------------------------------------------------------------- the watch

    @SuppressLint("MissingPermission")
    private fun listen(mine: Int) {
        while (going(mine)) {
            try {
                if (!allowed) throw IOException("not allowed")
                val s = adapter?.listenUsingRfcommWithServiceRecord("Vulti", SERVICE) ?: throw IOException("Bluetooth is off")
                if (!synchronized(lock) { (on && run == mine).also { if (it) server = s } }) { s.close(); return }
                while (going(mine)) {
                    val c = s.accept()
                    // The newest connection is the phone's: one it lost may not have ended here yet.
                    if (c.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) c.close()
                    else thread(name = "vulti-bluetooth-read", isDaemon = true) { serve(c, mine) }
                }
            } catch (e: Exception) {
                if (going(mine)) { Log.i(TAG, "watch link: ${e.message}"); pause(mine, 1_000) }
            } finally { synchronized(lock) { server.also { server = null } }?.let { try { it.close() } catch (e: Exception) {} } }
        }
    }

    // ------------------------------------------------------------- the phone

    @SuppressLint("MissingPermission")
    private fun seek(mine: Int) {
        val began = System.nanoTime()
        while (going(mine)) {
            for (d in watches()) {
                if (!going(mine)) return
                val s = try { d.createRfcommSocketToServiceRecord(SERVICE) } catch (e: Exception) { continue }
                if (!synchronized(lock) { (on && run == mine).also { if (it) trying = s } }) { try { s.close() } catch (e: Exception) {}; return }
                val up = try { s.connect(); true } catch (e: Exception) { false }
                synchronized(lock) { if (trying === s) trying = null }
                if (!up) { try { s.close() } catch (e: Exception) {}; continue }
                prefs.edit().putString(LAST, d.address).apply()
                serve(s, mine)
            }
            val was = synchronized(lock) { tried.also { tried = true } }
            if (!was) changed()
            // Quick while someone is opening the watch app, then easy on the battery.
            pause(mine, if (System.nanoTime() - began < 60_000_000_000) 1_000 else 5_000)
        }
    }

    // ------------------------------------------------------------------ both

    /** Reads [s] until it ends. */
    private fun serve(s: BluetoothSocket, mine: Int) {
        val old = synchronized(lock) {
            if (!on || run != mine) null else { val o = socket; socket = s; o ?: s }
        }
        if (old == null) { try { s.close() } catch (e: Exception) {}; return }
        if (old !== s) { try { old.close() } catch (e: Exception) {}; link.closeAll() }
        Log.i(TAG, "watch link: connected")
        changed()
        try {
            val input = DataInputStream(s.inputStream)
            while (true) {
                val n = input.readInt()
                if (n !in 1..maxMessage) throw IOException("a message of $n bytes")
                link.received(ByteArray(n).also { input.readFully(it) })
            }
        } catch (e: Exception) {
            Log.i(TAG, "watch link: ended")
        } finally {
            val was = synchronized(lock) { (socket === s).also { if (it) socket = null } }
            try { s.close() } catch (e: Exception) {}
            if (was) { link.closeAll(); changed() }
        }
    }

    /** One caller at a time ([WatchLink]). */
    override fun send(message: ByteArray) {
        val s = synchronized(lock) { socket } ?: throw IOException("no watch link")
        val n = message.size
        val head = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
        try { s.outputStream.write(head + message); s.outputStream.flush() } catch (e: IOException) {
            // The reader sees the end and tells the rest.
            try { s.close() } catch (x: Exception) {}
            throw e
        }
    }

    companion object {
        private const val TAG = "Vulti"
        private const val LAST = "last"
        /** Vulti's service on the watch. */
        val SERVICE: UUID = UUID.fromString("6f0b6c0e-3d0a-4f39-9a55-7c1f6a2f9e41")
    }
}
