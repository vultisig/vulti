// Process-wide pieces: lock when the app goes to the background, the
// clipboard with a 60 s clear, and the in-memory hand-off of a browser's save
// request from the autofill service to the app (so a password never travels
// in an Intent).
package com.vulti.app

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import java.security.SecureRandom

class VultiApp : Application() {
    private var started = 0

    override fun onCreate() {
        super.onCreate()
        com.vulti.engine.Words.preferred = { android.os.LocaleList.getDefault().let { l -> List(l.size()) { l[it] } } }
        IrohTrial.start(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (activity is Detached) return
                started++
                // In front again: the network may not be the one the app last saw.
                if (started == 1) com.vulti.engine.TailcatNode.networkChanged()
                Controller.get(activity).foreground = true
            }
            override fun onActivityStopped(activity: Activity) {
                if (activity is Detached) return
                started--
                // A light/dark switch recreates the activity: not a trip to the background.
                if (started <= 0 && !activity.isChangingConfigurations) {
                    started = 0
                    Controller.get(activity).foreground = false
                    Controller.get(activity).onBackground()
                }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}

/** An activity that never touches the vault (the debug-only demo): it does not count as the app being open. */
interface Detached

object Clip {
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0

    /** Copy; a password is marked sensitive and the clipboard is cleared 60 s after the last copy. */
    fun copy(context: Context, text: String, secret: Boolean) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("Vulti", text)
        if (secret && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        cm.setPrimaryClip(clip)
        if (!secret) return
        val mine = ++generation
        // An app in the background cannot read the clipboard, so this cannot
        // check that the password is still what is on it; it clears anyway.
        main.postDelayed({
            if (mine == generation) try { cm.clearPrimaryClip() } catch (_: Exception) {}
        }, 60_000)
    }
}

/** A save request waiting for the user, by one-time token. Held in memory for 5 minutes. */
object SaveHandoff {
    /** [loginPage]: the address shared to Vulti ("" from autofill, which is given the site only). */
    class Request(val site: String, val username: String, val password: String, val loginPage: String = "",
                  val at: Long = System.currentTimeMillis())

    private val held = HashMap<String, Request>()

    @Synchronized
    fun put(r: Request): String {
        held.entries.removeAll { System.currentTimeMillis() - it.value.at > 300_000 }
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        held[token] = r
        return token
    }

    @Synchronized
    fun take(token: String?): Request? = token?.let { held.remove(it) }?.takeIf { System.currentTimeMillis() - it.at <= 300_000 }
}

/**
 * Files shared to Vulti, from ShareActivity to MainActivity by one-time token, like [SaveHandoff].
 * MainActivity is exported: URIs in an extra could come from any app, a token only from this process.
 */
object FilesHandoff {
    private class Held(val uris: List<android.net.Uri>, val at: Long = System.currentTimeMillis())

    private val held = HashMap<String, Held>()

    @Synchronized
    fun put(uris: List<android.net.Uri>): String {
        held.entries.removeAll { System.currentTimeMillis() - it.value.at > 300_000 }
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        held[token] = Held(uris)
        return token
    }

    @Synchronized
    fun take(token: String?): List<android.net.Uri>? =
        token?.let { held.remove(it) }?.takeIf { System.currentTimeMillis() - it.at <= 300_000 }?.uris
}
