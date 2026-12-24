// The watch app's state: what it helps, whether it can, and the question when
// its phone asks it to join. The engine is CosignWatch. The counterpart of
// apple/Watch/WatchModel.swift.
package com.vulti.watch

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vulti.app.BluetoothLink
import com.vulti.app.DeviceRadio
import com.vulti.app.KeystoreIdentity
import com.vulti.engine.CosignWatch
import com.vulti.engine.CosignerServe
import com.vulti.engine.CosignerState
import com.vulti.engine.CosignerStore
import com.vulti.engine.DeniedException
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import com.vulti.engine.shownDevice
import com.vulti.engine.tr

/** One for the process; its state is read and written on the main thread. */
class WatchModel private constructor(private val app: Context) {
    /** One vault this watch helps. */
    class Helps(val vaultKey: ByteArray, val phone: String?)

    /** Joining, over everything else. */
    sealed class Joining {
        class Ask(val phone: String) : Joining()
        object Adding : Joining()
        class Done(val phone: String) : Joining()
        class Failed(val why: String) : Joining()
    }

    enum class Feel { ASK, YES, NO }

    var helps by mutableStateOf(emptyList<Helps>()); private set
    var joining by mutableStateOf<Joining?>(null)
    var connected by mutableStateOf(false); private set
    /** What stops it whatever the phone does, or null. */
    var blocked by mutableStateOf<String?>(null); private set
    /** The last answer that was no: gone at the next yes, or after a while. */
    var trouble by mutableStateOf<String?>(null); private set
    /** "Unlocked" or "Code sent", for ten seconds. */
    var helped by mutableStateOf<String?>(null); private set
    var allowed by mutableStateOf(false); private set

    /** The activity's: a vibration. */
    var feel: (Feel) -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val guard = app.getSystemService(KeyguardManager::class.java)
    private val prefs = app.getSharedPreferences("phones", Context.MODE_PRIVATE)
    private val secrets = WatchSecrets(app)
    private val store = CosignerStore(secrets)
    private val wrist = Wrist(app) { refresh() }
    private val link: BluetoothLink = BluetoothLink(app, watch = true) { refresh() }
    @Volatile private var front = false
    @Volatile private var identity: IdentityKeyProvider? = null
    private var answer: LinkedBlockingQueue<List<String>>? = null
    private var host = ""

    private val engine = CosignWatch(link.link, { identity ?: throw VultiException.DeviceKey("no identity") }, store, DeviceRadio(app),
        object : CosignWatch.Hooks {
            override fun ask(host: String) = this@WatchModel.ask(host)
            override fun joined(error: Throwable?) { main.post { this@WatchModel.joined(error) } }
            override fun changed() = refresh()
            override fun event(e: CosignerServe.Event) { main.post { this@WatchModel.event(e) } }
            override val foreground get() = front && wrist.worn && guard.isDeviceSecure && !guard.isDeviceLocked
        })

    /** On the watch's screen, or off it: it answers nothing from the background. */
    fun setFront(on: Boolean) {
        front = on
        if (on) {
            wrist.start()
            io.execute { load() }
        } else {
            wrist.stop()
            answer(null)
            // Closing the socket can wait on the radio.
            io.execute { if (!front) { link.setOn(false); engine.close(); refresh() } }
        }
    }

    /** The identity: made at the first launch on a watch with a screen lock, kept from then on. Then the phone may connect. */
    private fun load() {
        if (identity == null && guard.isDeviceSecure) try {
            identity = KeystoreIdentity.getOrCreate(app, vaultHere = secrets.accounts().isNotEmpty())
        } catch (e: Exception) { Log.e(TAG, "identity: ${e::class.java.simpleName}") }
        if (front && identity != null && mayNearby()) link.setOn(true)
        refresh()
    }

    private fun mayNearby() = NEARBY.all { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun refresh() {
        io.execute {
            val now = store.all().map { s -> Helps(s.vaultKey, prefs.getString(s.account, null) ?: s.names.minByOrNull { it.key }?.value) }
            val any = secrets.accounts().isNotEmpty()
            val on = engine.connected
            val stop = when {
                !guard.isDeviceSecure -> tr("Set a screen lock")
                !wrist.known -> tr("No wrist sensor")
                any && front && !wrist.worn -> tr("Put it on your wrist")
                else -> null
            }
            val may = mayNearby()
            main.post {
                // Locked: what it helps cannot be read, and is still so.
                if (now.isNotEmpty() || !any) helps = now
                connected = on; blocked = stop; allowed = may
            }
        }
    }

    private fun open() = phone?.let { tr("Open Vulti on {0}", it) } ?: tr("Open Vulti on your phone")

    /** The phone it helps, by name; null: not known. */
    val phone: String? get() = helps.firstOrNull()?.phone?.let(::shownDevice)

    /** The screen's one line: what it just did, "Ready", or what to do. */
    val status: String get() = when {
        !allowed -> tr("Allow Bluetooth")
        blocked != null -> blocked!!
        helps.isEmpty() -> tr("Add on your phone")
        else -> trouble ?: helped ?: if (connected) tr("Ready") else open()
    }
    val ready: Boolean get() = connected && allowed && blocked == null && trouble == null

    // ------------------------------------------------------------- joining

    /** On the engine's thread: waits for the answer. */
    private fun ask(phone: String): String? {
        val a = LinkedBlockingQueue<List<String>>()
        main.post { answer = a; host = phone; joining = Joining.Ask(phone); feel(Feel.ASK) }
        return a.take().firstOrNull()
    }

    /** Be a co-signer (its name), or Cancel (null). */
    fun answer(name: String?) {
        val a = answer ?: return
        answer = null
        joining = if (name == null) null else Joining.Adding
        a.put(listOfNotNull(name?.trim()?.take(64)?.ifEmpty { ownName }?.let { it } ))
    }

    val ownName: String get() = (Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL).trim().take(64).ifEmpty { "Watch" }

    private fun joined(e: Throwable?) {
        if (e != null) {
            Log.w(TAG, "join: ${e::class.java.simpleName}")
            feel(Feel.NO)
            val failed = Joining.Failed(when (e) {
                is DeniedException -> tr("Not added")
                is java.security.GeneralSecurityException, is java.security.ProviderException -> tr("Couldn't save")
                else -> tr("Try again on {0}", shownDevice(host))
            })
            joining = failed
            main.postDelayed({ if (joining === failed) joining = null }, 5_000)
            return
        }
        // Named as the phone names itself, whichever of the vault's devices it is.
        val phone = host
        io.execute {
            val edit = prefs.edit()
            for (a in secrets.accounts()) if (!prefs.contains(a)) edit.putString(a, phone)
            edit.apply()
        }
        feel(Feel.YES)
        val done = Joining.Done(phone)
        joining = done
        refresh()
        // It waits a little for the first session, so "Ready" follows it.
        fun clear(left: Int) { if (joining === done) { if (connected || left == 0) joining = null else main.postDelayed({ clear(left - 1) }, 1_000) } }
        main.postDelayed({ clear(6) }, 2_000)
    }

    // ------------------------------------------------------------- helping

    private fun event(e: CosignerServe.Event) {
        when (e) {
            CosignerServe.Event.Unlocked -> help(tr("Unlocked"))
            CosignerServe.Event.Code -> help(tr("Code sent"))
            is CosignerServe.Event.Refused -> when (e.reason) {
                "far" -> refused(phone?.let { tr("Too far from {0}", it) } ?: tr("Too far from your phone"))
                "epoch" -> refused(phone?.let { tr("Add again on {0}", it) } ?: tr("Add again on your phone"))
                "locked" -> refused(tr("Watch locked"))
            }
        }
    }

    private fun help(line: String) {
        feel(Feel.YES)
        trouble = null
        helped = line
        main.removeCallbacksAndMessages(FADE)
        main.postDelayed({ helped = null }, FADE, 10_000)
    }

    private fun refused(line: String) {
        trouble = line
        main.removeCallbacksAndMessages(TROUBLE)
        main.postDelayed({ trouble = null }, TROUBLE, 10_000)
    }

    /** Stop being a co-signer: the share goes. */
    fun stop(h: Helps) {
        trouble = null; helped = null
        io.execute { engine.stop(h.vaultKey); prefs.edit().remove(CosignerState.account(h.vaultKey)).apply(); refresh() }
    }

    companion object {
        private const val TAG = "Vulti"
        private val FADE = Any()
        private val TROUBLE = Any()
        val NEARBY = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        private var one: WatchModel? = null
        /** Main thread. */
        fun get(context: Context): WatchModel = one ?: WatchModel(context.applicationContext).also { one = it }
    }
}
