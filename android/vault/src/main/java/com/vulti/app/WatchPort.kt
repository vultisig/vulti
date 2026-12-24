// The paired watch, as the phone app has it (docs/APP-PROTOCOL.md "A watch
// and its phone"): the Bluetooth link to its app, and this phone's radio.
package com.vulti.app

import android.content.Context
import android.content.pm.PackageManager
import com.vulti.engine.NearRadio
import com.vulti.engine.WatchLink
import com.vulti.engine.tr

interface WatchPort {
    val link: WatchLink
    val radio: NearRadio
    /** The watch app is running and takes messages. */
    val reachable: Boolean
    /** It is being looked for, and may still answer: worth a short wait. */
    val connecting: Boolean
    /** A watch is paired; or, until Android lets the app see that, one may be. */
    val hasWatch: Boolean
    /** Why no watch can be reached at all, for the screen; null when one can. */
    val trouble: String?
    /** Looks for the watch app (true), or lets it go. */
    fun setOn(on: Boolean)
}

object WatchPorts {
    /** The link, or null on a phone with no Bluetooth: then nothing about a watch is offered. [changed] on any thread. */
    fun make(context: Context, changed: () -> Unit): WatchPort? =
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) BluetoothWatch(context, changed) else null
}

private class BluetoothWatch(context: Context, changed: () -> Unit) : WatchPort {
    private val bluetooth = BluetoothLink(context, watch = false, changed)
    override val link get() = bluetooth.link
    override val radio = DeviceRadio(context)
    override val reachable get() = bluetooth.reachable
    override val connecting get() = bluetooth.connecting
    override val hasWatch get() = !bluetooth.allowed || bluetooth.watches().isNotEmpty()
    override val trouble get() = when {
        !bluetooth.allowed -> tr("Allow Nearby devices for Vulti in Android's Settings")
        !bluetooth.enabled -> tr("Turn on Bluetooth")
        bluetooth.watches().isEmpty() -> tr("No watch is paired with this phone")
        else -> null
    }
    override fun setOn(on: Boolean) = bluetooth.setOn(on)
}

/** A watch in Settings, with the vault's devices (APP-UI.md "Co-signers"). */
data class WatchRow(
    val id: Int, val name: String, val detail: String,
    /** Its share is from before the last key change: it helps no more until added again. */
    val leftOut: Boolean,
    /** Nothing it holds opens the vault any more: Remove needs no key change. */
    val dead: Boolean,
)
